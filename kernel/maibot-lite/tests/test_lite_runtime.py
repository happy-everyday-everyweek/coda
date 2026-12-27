"""Android Lite 入口的公开消息边界测试。"""

from concurrent.futures import Future
from pathlib import Path
from types import SimpleNamespace
from typing import Any, Dict, List
from unittest.mock import AsyncMock

import asyncio
import threading

import pytest

from src.lite_runtime import AndroidLiteDriver, LiteRuntime
from src.platform_io import DeliveryStatus, DriverKind, RouteKey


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
    import src.lite_runtime as lite_runtime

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
    import src.lite_runtime as lite_runtime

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
    import src.lite_runtime as lite_runtime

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
