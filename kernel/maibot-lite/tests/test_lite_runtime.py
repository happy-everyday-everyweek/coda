"""Android Lite 入口的公开消息边界测试。"""

from concurrent.futures import Future
from pathlib import Path
from types import SimpleNamespace
from typing import Any, Dict, List, Optional
from unittest.mock import AsyncMock

import asyncio
import threading

import pytest

from src.lite_runtime import AndroidLiteDriver, LiteRuntime
from src.platform_io import DeliveryStatus, DriverKind, RouteKey
import src.lite_runtime as lite_runtime


@pytest.mark.asyncio
async def test_local_driver_delivers_text_to_android_listener() -> None:
    received: List[Dict[str, Any]] = []
    driver = AndroidLiteDriver(received.append)
    message = SimpleNamespace(
        message_id="reply-1",
        processed_plain_text="我在。",
        raw_message=SimpleNamespace(components=[]),
    )
    route = RouteKey(platform="android", account_id="assistant")

    receipt = await driver.send_message(message, route)

    assert received == [{"id": "reply-1", "text": "我在。"}]
    assert receipt.status == DeliveryStatus.SENT
    assert receipt.driver_kind == DriverKind.LOCAL
    assert receipt.external_message_id == "reply-1"


@pytest.mark.asyncio
async def test_runtime_routes_user_text_through_chat_bot(tmp_path: Path) -> None:
    runtime = LiteRuntime(tmp_path, on_message=lambda _: None)
    fake_bot = SimpleNamespace(message_process=AsyncMock())
    fake_manager = SimpleNamespace(
        start=AsyncMock(),
        ensure_builtin_hook_specs_registered=lambda: None,
        _hook_dispatcher=SimpleNamespace(stop=AsyncMock()),
    )
    fake_prompts = SimpleNamespace(load_prompts=lambda: None)
    runtime._chat_bot = fake_bot
    runtime._plugin_manager = fake_manager
    runtime._prompt_manager = fake_prompts
    runtime._chat_manager = SimpleNamespace(initialize=AsyncMock())

    await runtime.start()
    await runtime.send("你好")

    fake_manager.start.assert_not_awaited()
    payload = fake_bot.message_process.await_args.args[0]
    assert payload["message_info"]["platform"] == "android"
    assert payload["message_info"]["user_info"]["user_id"] == "local_user"
    assert payload["message_info"]["group_info"] is None
    assert payload["message_segment"] == {"type": "text", "data": "你好"}
    assert payload["message_info"]["additional_config"]["account_id"] == "assistant"

    await runtime.stop()


@pytest.mark.asyncio
async def test_runtime_reopen_does_not_deadlock_on_previous_teardown(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """A new runtime must tear down the previous owner without taking its lock again."""
    previous = LiteRuntime(tmp_path / "previous", on_message=lambda _: None)
    current = LiteRuntime(tmp_path / "current", on_message=lambda _: None)
    previous._started = True
    previous._owner_loop = asyncio.get_running_loop()
    teardown_finished = asyncio.Event()

    async def stop_previous() -> None:
        previous._started = False
        teardown_finished.set()

    async def start_current() -> None:
        current._started = True

    previous._stop_locked = stop_previous  # type: ignore[method-assign]
    current._start_locked = start_current  # type: ignore[method-assign]
    monkeypatch.setattr(lite_runtime, "_ACTIVE_RUNTIME", previous)

    await asyncio.wait_for(current.start(), timeout=0.5)

    assert teardown_finished.is_set()
    assert current.is_started
    assert lite_runtime._ACTIVE_RUNTIME is current

    current._started = False
    monkeypatch.setattr(lite_runtime, "_ACTIVE_RUNTIME", None)


@pytest.mark.asyncio
async def test_runtime_bridge_reports_success_error_and_ignores_cancellation(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    errors: List[str] = []
    error_seen = threading.Event()

    class FakeRuntime:
        def __init__(self, *args: Any, **kwargs: Any) -> None:
            pass

        async def send(self, *args: Any, **kwargs: Any) -> None:
            return None

        async def notify_event(self, *args: Any, **kwargs: Any) -> None:
            raise RuntimeError("event failed")

        async def stop(self) -> None:
            return None

    def on_error(message: str) -> None:
        errors.append(message)
        error_seen.set()

    monkeypatch.setattr(lite_runtime, "LiteRuntime", FakeRuntime)
    bridge = lite_runtime.LiteRuntimeBridge(str(tmp_path), lambda _: None, on_error=on_error)
    try:
        assert bridge.send("ok") == "accepted"
        bridge.notify_event("bad")
        assert error_seen.wait(1)
        assert errors == ["event failed"]

        cancelled: Future[None] = Future()
        cancelled.cancel()
        bridge._report_failure(cancelled)
        assert errors == ["event failed"]
    finally:
        bridge.close()


@pytest.mark.asyncio
async def test_runtime_bridge_stops_thread_after_stop_timeout(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    class HangingRuntime:
        def __init__(self, *args: Any, **kwargs: Any) -> None:
            pass

        async def stop(self) -> None:
            await asyncio.Future()

    monkeypatch.setattr(lite_runtime, "LiteRuntime", HangingRuntime)
    monkeypatch.setattr(lite_runtime, "_STOP_TIMEOUT_SECONDS", 0.01)
    bridge = lite_runtime.LiteRuntimeBridge(str(tmp_path), lambda _: None)

    with pytest.raises(TimeoutError):
        bridge.close()

    assert not bridge._thread.is_alive()


def _active_bridge(tmp_path: Path, monkeypatch: pytest.MonkeyPatch, shutdown: Any) -> lite_runtime.LiteRuntimeBridge:
    """Use a real bridge loop and stop path; replace only the underlying services."""
    from src.chat.heart_flow.heartflow_manager import heartflow_manager

    monkeypatch.setattr(heartflow_manager, "shutdown", shutdown)
    bridge = lite_runtime.LiteRuntimeBridge(str(tmp_path), lambda _: None)
    owner = bridge._runtime
    owner._owner_loop = bridge._loop
    owner._started = True
    owner._driver = AndroidLiteDriver(owner._on_message)
    owner._plugin_manager = SimpleNamespace(_hook_dispatcher=SimpleNamespace(stop=AsyncMock()))
    monkeypatch.setattr(lite_runtime, "_ACTIVE_RUNTIME", owner)
    return bridge


async def _wait_for_second_cancel(release: asyncio.Event, escalated: threading.Event) -> None:
    try:
        await asyncio.Future()
    except asyncio.CancelledError:
        try:
            await release.wait()
        except asyncio.CancelledError:
            escalated.set()
            raise


@pytest.mark.parametrize("stuck_shutdown", [False, True])
def test_start_finishing_at_close_deadline_rolls_back_on_owner_loop(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, stuck_shutdown: bool
) -> None:
    from src.chat.heart_flow.heartflow_manager import heartflow_manager

    entered = threading.Event()
    finish_start = asyncio.Event()
    release = asyncio.Event()
    escalated = threading.Event()
    startup_task: Optional[asyncio.Task[Any]] = None
    cleanup_loops: List[asyncio.AbstractEventLoop] = []

    async def shutdown() -> None:
        cleanup_loops.append(asyncio.get_running_loop())
        if stuck_shutdown:
            # Queue rollback first so its cancellation and Runner cancellation
            # both reach this child before it resumes, regardless of task order.
            assert startup_task is not None
            startup_task.cancel()
            await _wait_for_second_cancel(release, escalated)

    manager = SimpleNamespace(remove_driver=AsyncMock(), stop=AsyncMock())
    monkeypatch.setattr(heartflow_manager, "shutdown", shutdown)
    monkeypatch.setattr("src.platform_io.get_platform_io_manager", lambda: manager)
    monkeypatch.setattr(lite_runtime, "_ACTIVE_RUNTIME", None)
    monkeypatch.setattr(lite_runtime, "_STOP_TIMEOUT_SECONDS", 0.2)
    bridge = lite_runtime.LiteRuntimeBridge(str(tmp_path), lambda _: None)
    owner = bridge._runtime
    owner._plugin_manager = SimpleNamespace(_hook_dispatcher=SimpleNamespace(stop=AsyncMock()))
    stop = owner.stop

    async def start_locked() -> None:
        nonlocal startup_task
        startup_task = asyncio.current_task()
        entered.set()
        await finish_start.wait()
        owner._driver = AndroidLiteDriver(owner._on_message)
        owner._started = True

    async def stop_at_deadline() -> None:
        try:
            await stop()
        finally:
            # Wake startup in the same loop turn that the lock waiter times out.
            finish_start.set()

    monkeypatch.setattr(owner, "_start_locked", start_locked)
    monkeypatch.setattr(owner, "stop", stop_at_deadline)
    startup = asyncio.run_coroutine_threadsafe(owner.start(), bridge._loop)
    try:
        assert entered.wait(2)
        with pytest.raises(TimeoutError):
            bridge.close()

        bridge._thread.join(2)
        assert bridge.is_terminated()
        assert escalated.is_set() == stuck_shutdown
    finally:
        if not bridge.is_terminated():
            bridge._loop.call_soon_threadsafe(release.set)
            bridge._thread.join(2)
    assert startup.cancelled()
    assert lite_runtime._ACTIVE_RUNTIME is None
    assert not owner.is_started
    assert cleanup_loops == [bridge._loop]
    manager.remove_driver.assert_awaited_once_with("android.local")
    manager.stop.assert_awaited_once()
    owner._plugin_manager._hook_dispatcher.stop.assert_awaited_once()
    next_owner = LiteRuntime(tmp_path, lambda _: None)
    monkeypatch.setattr(next_owner, "_start_locked", AsyncMock())
    asyncio.run(next_owner.start())
    assert lite_runtime._ACTIVE_RUNTIME is next_owner


@pytest.mark.asyncio
async def test_cross_loop_handoff_escalates_stuck_cleanup_on_retiring_loop(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    release = asyncio.Event()
    escalated = threading.Event()

    async def shutdown() -> None:
        await _wait_for_second_cancel(release, escalated)

    manager = SimpleNamespace(remove_driver=AsyncMock(), stop=AsyncMock())
    monkeypatch.setattr("src.platform_io.get_platform_io_manager", lambda: manager)
    bridge = _active_bridge(tmp_path, monkeypatch, shutdown)
    monkeypatch.setattr(lite_runtime, "_STOP_TIMEOUT_SECONDS", 0.4)
    next_owner = LiteRuntime(tmp_path, lambda _: None)
    monkeypatch.setattr(next_owner, "_start_locked", AsyncMock())
    try:
        with pytest.raises(TimeoutError):
            await next_owner.start()
        await asyncio.to_thread(bridge.close)
        assert escalated.is_set()
        assert bridge.is_terminated()
        assert lite_runtime._ACTIVE_RUNTIME is None
        manager.remove_driver.assert_awaited_once_with("android.local")
        manager.stop.assert_awaited_once()
        bridge._runtime._plugin_manager._hook_dispatcher.stop.assert_awaited_once()
        await next_owner.start()
        assert lite_runtime._ACTIVE_RUNTIME is next_owner
    finally:
        if not bridge.is_terminated():
            bridge._loop.call_soon_threadsafe(release.set)
            await asyncio.to_thread(bridge.close)


@pytest.mark.asyncio
async def test_cancelled_cross_loop_handoff_cannot_release_driver_early(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    entered = threading.Event()
    release = asyncio.Event()
    calls: List[str] = []

    async def shutdown() -> None:
        entered.set()
        await release.wait()

    async def remove_driver(driver_id: str) -> None:
        calls.append(f"remove {driver_id}")

    manager = SimpleNamespace(remove_driver=remove_driver, stop=AsyncMock())
    monkeypatch.setattr("src.platform_io.get_platform_io_manager", lambda: manager)
    bridge = _active_bridge(tmp_path, monkeypatch, shutdown)
    cancelled = LiteRuntime(tmp_path, lambda _: None)
    next_owner = LiteRuntime(tmp_path, lambda _: None)

    async def start_next() -> None:
        assert bridge.is_terminated()
        calls.append("register android.local")

    monkeypatch.setattr(next_owner, "_start_locked", start_next)
    try:
        handoff = asyncio.create_task(cancelled.start())
        assert await asyncio.to_thread(entered.wait, 2)
        handoff.cancel()
        with pytest.raises(asyncio.CancelledError):
            await handoff
        reopen = asyncio.create_task(next_owner.start())
        await asyncio.sleep(0)
        assert not reopen.done()
        assert calls == []
        bridge._loop.call_soon_threadsafe(release.set)
        await asyncio.wait_for(reopen, timeout=2)
        assert calls == ["remove android.local", "register android.local"]
        assert lite_runtime._ACTIVE_RUNTIME is next_owner
    finally:
        if not bridge.is_terminated():
            bridge._loop.call_soon_threadsafe(release.set)
            await asyncio.to_thread(bridge.close)


@pytest.mark.asyncio
@pytest.mark.parametrize("closed", [False, True])
async def test_unavailable_owner_loop_rejects_handoff(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, closed: bool
) -> None:
    previous = LiteRuntime(tmp_path, lambda _: None)
    previous._started = True
    previous._owner_loop = asyncio.new_event_loop()
    if closed:
        previous._owner_loop.close()
    monkeypatch.setattr(lite_runtime, "_ACTIVE_RUNTIME", previous)
    current = LiteRuntime(tmp_path, lambda _: None)
    try:
        with pytest.raises(RuntimeError, match="事件循环不可用"):
            await asyncio.wait_for(current.start(), timeout=0.5)
        assert lite_runtime._ACTIVE_RUNTIME is previous
        assert previous.is_started
    finally:
        previous._owner_loop.close()


@pytest.mark.parametrize("timeout", [True, False])
def test_real_stop_runs_remaining_steps_after_shutdown_failure(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, timeout: bool
) -> None:
    hooks_stopped = asyncio.Event()

    async def shutdown() -> None:
        if timeout:
            try:
                await asyncio.Future()
            except asyncio.CancelledError:
                # A slow cancellation handler must not consume the budget for later steps.
                await hooks_stopped.wait()
                raise
        raise RuntimeError("shutdown failed")

    manager = SimpleNamespace(remove_driver=AsyncMock(), stop=AsyncMock())
    monkeypatch.setattr("src.platform_io.get_platform_io_manager", lambda: manager)
    bridge = _active_bridge(tmp_path, monkeypatch, shutdown)
    bridge._runtime._plugin_manager._hook_dispatcher.stop.side_effect = hooks_stopped.set
    monkeypatch.setattr(lite_runtime, "_STOP_TIMEOUT_SECONDS", 0.4)

    with pytest.raises(TimeoutError if timeout else RuntimeError, match="heartflow shutdown"):
        bridge.close()

    assert bridge.is_terminated()
    manager.remove_driver.assert_awaited_once_with("android.local")
    manager.stop.assert_awaited_once()
    bridge._runtime._plugin_manager._hook_dispatcher.stop.assert_awaited_once()
    assert bridge._runtime._driver is None
    assert lite_runtime._ACTIVE_RUNTIME is None


@pytest.mark.parametrize("expire_runner_timeout", [False, True])
@pytest.mark.filterwarnings("ignore:.*executor.*joining.*:RuntimeWarning")
def test_live_executor_after_join_timeout_blocks_bridge_creation(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, expire_runner_timeout: bool
) -> None:
    entered = threading.Event()
    release = threading.Event()

    def block() -> None:
        entered.set()
        release.wait(5)

    bridge = lite_runtime.LiteRuntimeBridge(str(tmp_path), lambda _: None)
    monkeypatch.setattr(lite_runtime, "_STOP_TIMEOUT_SECONDS", 0.2)
    if expire_runner_timeout:
        # Make Runner give up on the worker before the caller finishes joining.
        monkeypatch.setattr(asyncio.constants, "THREAD_JOIN_TIMEOUT", 0.05)
    try:
        asyncio.run_coroutine_threadsafe(asyncio.to_thread(block), bridge._loop)
        assert entered.wait(2)
        with pytest.raises(TimeoutError, match="事件循环未能按时退出"):
            bridge.close()
        assert not bridge.is_terminated()
        with pytest.raises(RuntimeError, match="事件循环已停止"):
            bridge.notify_event("late event")
        with pytest.raises(RuntimeError, match="事件循环尚未退出"):
            lite_runtime.LiteRuntimeBridge(str(tmp_path), lambda _: None)
    finally:
        release.set()
        bridge._thread.join(2)
    assert bridge.is_terminated()
    lite_runtime.LiteRuntimeBridge(str(tmp_path), lambda _: None).close()


@pytest.mark.parametrize("startup_blocker", ["get_loop", "ready_callback"])
def test_bridge_startup_timeout_retires_late_thread_and_recovers(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, startup_blocker: str
) -> None:
    """A stalled startup must not strand an event loop or block the caller forever."""
    entered = threading.Event()
    release = threading.Event()
    created: List[lite_runtime.LiteRuntimeBridge] = []
    outcome: List[Any] = []
    monkeypatch.setattr(lite_runtime, "_STARTUP_TIMEOUT_SECONDS", 0.05)

    original_run = lite_runtime.LiteRuntimeBridge._run

    def capture_run(bridge: lite_runtime.LiteRuntimeBridge) -> None:
        created.append(bridge)
        original_run(bridge)

    monkeypatch.setattr(lite_runtime.LiteRuntimeBridge, "_run", capture_run)
    if startup_blocker == "get_loop":
        original_get_loop = asyncio.Runner.get_loop

        def blocked_get_loop(runner: asyncio.Runner) -> asyncio.AbstractEventLoop:
            entered.set()
            release.wait(2)
            return original_get_loop(runner)

        monkeypatch.setattr(asyncio.Runner, "get_loop", blocked_get_loop)
    else:
        original_ready = lite_runtime.LiteRuntimeBridge._mark_ready

        def blocked_ready(bridge: lite_runtime.LiteRuntimeBridge) -> None:
            entered.set()
            release.wait(2)
            original_ready(bridge)

        monkeypatch.setattr(lite_runtime.LiteRuntimeBridge, "_mark_ready", blocked_ready)

    def construct() -> None:
        try:
            outcome.append(lite_runtime.LiteRuntimeBridge(str(tmp_path), lambda _: None))
        except BaseException as exc:  # noqa: BLE001 - assert the constructor's public failure
            outcome.append(exc)

    caller = threading.Thread(target=construct, name="bridge-constructor")
    caller.start()
    try:
        assert entered.wait(1)
        caller.join(1)
        assert not caller.is_alive()
        assert len(outcome) == 1
        assert isinstance(outcome[0], TimeoutError)
        assert len(created) == 1
        late_thread = created[0]._thread
        assert late_thread.is_alive()

        with pytest.raises(RuntimeError, match="事件循环尚未退出"):
            lite_runtime.LiteRuntimeBridge(str(tmp_path), lambda _: None)

        release.set()
        late_thread.join(2)
        assert not late_thread.is_alive()

        recovered = lite_runtime.LiteRuntimeBridge(str(tmp_path), lambda _: None)
        recovered.close()
    finally:
        release.set()
        caller.join(2)
        for bridge in created:
            bridge._thread.join(2)


def test_bridge_startup_failure_preserves_initialization_cause(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    failure = RuntimeError("runner initialization failed")

    def fail_get_loop(runner: asyncio.Runner) -> asyncio.AbstractEventLoop:
        raise failure

    monkeypatch.setattr(asyncio.Runner, "get_loop", fail_get_loop)

    with pytest.raises(RuntimeError, match="事件循环启动失败") as raised:
        lite_runtime.LiteRuntimeBridge(str(tmp_path), lambda _: None)

    assert raised.value.__cause__ is failure


def test_bridge_ready_and_timeout_race_has_one_terminal_state(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """Ready and abandonment contend under one lock and leave one terminal state."""
    bridge = lite_runtime.LiteRuntimeBridge.__new__(lite_runtime.LiteRuntimeBridge)
    bridge._ready = threading.Event()
    bridge._startup_guard = threading.Lock()
    bridge._startup_state = "starting"
    bridge._failure = None
    bridge._loop = None
    bridge._thread = threading.Thread()
    monkeypatch.setattr(lite_runtime, "_begin_retirement", lambda _: True)

    start = threading.Barrier(3)
    finished: List[str] = []

    def mark_ready() -> None:
        start.wait()
        bridge._mark_ready()
        finished.append("ready")

    def abandon() -> None:
        start.wait()
        state, _ = bridge._abandon_startup()
        finished.append(state)

    ready_thread = threading.Thread(target=mark_ready)
    abandon_thread = threading.Thread(target=abandon)
    ready_thread.start()
    abandon_thread.start()
    start.wait()
    ready_thread.join(1)
    abandon_thread.join(1)

    assert not ready_thread.is_alive()
    assert not abandon_thread.is_alive()
    assert len(finished) == 2
    assert all(item in {"abandoned", "ready"} for item in finished)
    assert bridge._startup_state in {"abandoned", "ready"}
    if bridge._startup_state == "ready":
        assert finished == ["ready", "ready"]
    else:
        assert sorted(finished) == ["abandoned", "ready"]
    assert bridge._ready.is_set() is (bridge._startup_state == "ready")
