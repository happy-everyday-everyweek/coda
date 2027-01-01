"""单用户 Android 嵌入入口，不创建网络服务或插件子进程。"""

from concurrent.futures import Future, ThreadPoolExecutor
from contextlib import asynccontextmanager
from pathlib import Path
from typing import TYPE_CHECKING, Any, AsyncIterator, Callable, Dict, List, Optional, Set
from uuid import uuid4

import asyncio
import os
import threading

from src.common.paths import INSTANCE_DIRECTORY_ENV
from src.platform_io import DeliveryReceipt, DeliveryStatus, DriverDescriptor, DriverKind, RouteBinding, RouteKey
from src.platform_io.drivers.base import PlatformIODriver

if TYPE_CHECKING:
    from src.chat.message_receive.message import SessionMessage

MessageListener = Callable[[Dict[str, str]], None]
ErrorListener = Callable[[str], None]
PLATFORM = "android"
ACCOUNT_ID = "assistant"
USER_ID = "local_user"
_STOP_TIMEOUT_SECONDS = 30
# Bridge construction must never hold a Kotlin queue forever while Runner initializes.
_STARTUP_TIMEOUT_SECONDS = 30


class AndroidLiteDriver(PlatformIODriver):
    """把主链已经决定发送的消息交给宿主，不模拟模型回复。"""

    def __init__(self, listener: MessageListener) -> None:
        super().__init__(
            DriverDescriptor(
                driver_id="android.local",
                kind=DriverKind.LOCAL,
                platform=PLATFORM,
                account_id=ACCOUNT_ID,
            )
        )
        self._listener = listener

    async def send_message(
        self,
        message: "SessionMessage",
        route_key: RouteKey,
        metadata: Optional[Dict[str, Any]] = None,
    ) -> DeliveryReceipt:
        """将一段真实回复投递给宿主监听器。"""
        text = message.processed_plain_text.strip()
        if text:
            self._listener({"id": message.message_id, "text": text})
        return DeliveryReceipt(
            internal_message_id=message.message_id,
            route_key=route_key,
            status=DeliveryStatus.SENT,
            driver_id=self.driver_id,
            driver_kind=DriverKind.LOCAL,
            external_message_id=message.message_id,
        )


# 注册 driver / 启停 Broker 必须进程内串行（#118、#824）。每座桥有自己的
# 事件循环，不能共用 asyncio.Lock，也不能各锁各的。线程锁只保护屏障的交接，
# 等待时让出事件循环，否则旧实例在自己的循环上就无法完成关停。
_LIFECYCLE_GUARD = threading.Lock()
_LIFECYCLE_DONE: Optional[Future[None]] = None
_RETIRING_THREADS: Set[threading.Thread] = set()

# 当前活动的运行时实例（#119）。旧实例的异步 stop 据此判断自己是否还拥有
# heartflow / platform io 这些模块级单例，不拥有就只清理自己的资源。
_ACTIVE_RUNTIME: "LiteRuntime | None" = None


def _begin_retirement(thread: threading.Thread) -> bool:
    # 每个线程只请求一次 stop，尤其不能在清理默认执行器时再次停循环。
    with _LIFECYCLE_GUARD:
        if thread in _RETIRING_THREADS:
            return False
        _RETIRING_THREADS.add(thread)
        return True


def _check_retired_threads() -> None:
    # 守护线程退出前还会等默认执行器；stop 完成不等于线程已经退出。
    with _LIFECYCLE_GUARD:
        _RETIRING_THREADS.difference_update([t for t in _RETIRING_THREADS if not t.is_alive()])
        if _RETIRING_THREADS:
            raise RuntimeError("上一个 MaiBot Lite 事件循环尚未退出")


@asynccontextmanager
async def _lifecycle_lock() -> AsyncIterator[None]:
    global _LIFECYCLE_DONE
    while True:
        with _LIFECYCLE_GUARD:
            pending = _LIFECYCLE_DONE
            if pending is None:
                _LIFECYCLE_DONE = done = Future()
                break
        # 取消某个等待者不能提前释放其他等待者共用的屏障。
        await asyncio.shield(asyncio.wrap_future(pending))
    try:
        yield
    finally:
        with _LIFECYCLE_GUARD:
            # Publish completion before opening the next handoff slot. Otherwise a
            # new runtime can observe None and start while the previous teardown
            # waiters are still being released.
            done.set_result(None)
            _LIFECYCLE_DONE = None


class LiteRuntime:
    """MaiBot 的单会话异步入口；所有公开调用必须在同一事件循环执行。"""

    def __init__(
        self,
        instance_dir: Path,
        on_message: MessageListener,
        on_error: Optional[ErrorListener] = None,
        user_name: str = "你",
        nickname: str = "麦麦",
    ) -> None:
        self._instance_dir = Path(instance_dir).expanduser().resolve()
        self._on_message = on_message
        self._on_error = on_error
        self._user_name = user_name
        self._nickname = nickname
        self._chat_bot: Any = None
        self._plugin_manager: Any = None
        self._prompt_manager: Any = None
        self._driver: Optional[AndroidLiteDriver] = None
        self._owner_loop: Optional[asyncio.AbstractEventLoop] = None
        self._bridge_thread: Optional[threading.Thread] = None
        self._teardown: Optional[Future[None]] = None
        self._started = False

    @property
    def is_started(self) -> bool:
        return self._started

    def _prepare_configuration(self) -> None:
        """在首次业务导入前固定实例目录，隔离 Android 私有数据。"""
        if self._chat_bot is not None:
            return
        self._instance_dir.mkdir(parents=True, exist_ok=True)
        os.environ[INSTANCE_DIRECTORY_ENV] = str(self._instance_dir)

        from src.chat.message_receive.bot import chat_bot
        from src.chat.message_receive.chat_manager import chat_manager
        from src.common.runtime_loop import set_main_loop
        from src.config.config import config_manager, global_config
        from src.plugin_runtime.integration import get_plugin_runtime_manager
        from src.prompt.prompt_manager import prompt_manager

        global_config.bot.platforms = [f"{PLATFORM}:{ACCOUNT_ID}"]
        global_config.bot.nickname = self._nickname
        global_config.maim_message.enabled = False
        global_config.webui.enabled = False
        global_config.plugin_runtime.enabled = False
        global_config.a_memorix.plugin.enabled = False
        global_config.agent.enabled = False
        global_config.mcp.enable = False
        global_config.mcp.servers = []
        self._chat_bot = chat_bot
        self._plugin_manager = get_plugin_runtime_manager()
        self._prompt_manager = prompt_manager
        self._chat_manager = chat_manager
        self._config_manager = config_manager
        set_main_loop(asyncio.get_running_loop())

    async def start(self) -> None:
        """初始化聊天、持久化和进程内路由，不启动原项目 MainSystem。"""
        if self._started and self._teardown is None:
            return
        # start 必须串行（#118）：_started 要到函数末尾才置 True，
        # send 与 notify_event 并发进来会两次执行 register_driver，
        # Broker 已启动时那里直接 raise，本次消息/事件就失败了。
        async with _lifecycle_lock():
            if self._started and self._teardown is None:
                return
            global _ACTIVE_RUNTIME
            # 新实例启动前先送走旧实例（OCR #824）。已持有交接锁，不能调用
            # 会再次取锁的 stop()；旧心流和任务必须在创建它们的循环上释放。
            previous = _ACTIVE_RUNTIME
            if previous is not None:
                await previous._stop_owner_locked()
            _check_retired_threads()
            self._teardown = None
            await self._start_locked()
            # 所有权在锁内认领（OCR #824）：锁外赋值时旧 stop 可能已把
            # 指针判成 None/旧值并认领全局，await 间隙新实例启动后，
            # 旧 stop 恢复执行会把新实例的单例一起拆掉。
            with _LIFECYCLE_GUARD:
                if self._bridge_thread not in _RETIRING_THREADS:
                    self._owner_loop = asyncio.get_running_loop()
                    _ACTIVE_RUNTIME = self
                    return
            # close 可能在等交接锁时超时。不能发布即将退出的 owner，也不能
            # 再等 stop 取锁；趁还在所属循环并持有交接锁，直接回滚本次启动。
            await self._stop_locked()
            raise asyncio.CancelledError

    async def _start_locked(self) -> None:
        self._prepare_configuration()
        # 重新进入 Bot 页会重建运行时，但心流管理器是模块级单例：
        # 上次关闭把它置为关停后不会自己恢复，这里显式复位，否则消息会被静默丢弃。
        from src.chat.heart_flow.heartflow_manager import heartflow_manager

        await heartflow_manager.reset()
        # create_bridge 只把模型配置写到磁盘，这里的 ConfigManager 是 import 时读进内存的，
        # 不重载就会出现「设置里换了模型、实际仍走旧模型」。
        from src.config.config import config_manager

        try:
            await config_manager.reload_config(changed_scopes=["model"])
        except Exception as exc:  # noqa: BLE001 - 配置坏了也不能拦住启动，先用上次读到的值
            from src.common.logger import get_logger

            get_logger("lite").warning(f"模型配置重载失败，继续使用上次的配置：{exc}")
        await asyncio.to_thread(self._prompt_manager.load_prompts)
        # 原项目按 disabled 直接 return，未注册 Hook；Lite 仍需这些无插件 Hook 通过。
        self._plugin_manager.ensure_builtin_hook_specs_registered()
        await self._chat_manager.initialize()

        from src.platform_io import get_platform_io_manager

        manager = get_platform_io_manager()
        self._driver = AndroidLiteDriver(self._on_message)
        # add_driver 而不是 register_driver（OCR #824）：旧实例 teardown 失败
        # 或竞态残留时 Broker 可能仍在跑，register_driver 直接 raise；
        # add_driver 对运行中 Broker 注册并启动驱动，未启动时等价 register。
        # 同 id 残留先移除，避免 duplicate android.local。
        await manager.remove_driver(self._driver.driver_id)
        await manager.add_driver(self._driver)
        route = RouteKey(platform=PLATFORM, account_id=ACCOUNT_ID)
        binding = RouteBinding(
            route_key=route,
            driver_id=self._driver.driver_id,
            driver_kind=DriverKind.LOCAL,
        )
        manager.bind_send_route(binding)
        manager.bind_receive_route(binding)
        await manager.start()
        self._started = True

    async def send(self, text: str, reply_to: str | None = None, message_id: str | None = None) -> None:
        """发送用户文本；reply_to 非空时按 MaiBot 标准 reply 段引用原消息。

        message_id 允许由宿主给出，使本地消息记录与内核消息库使用同一个 id，
        这样后续 reply 段回查原消息时也能命中。
        """
        content = text.strip()
        if not content:
            raise ValueError("消息不能为空")
        await self.start()
        segments = []
        if reply_to:
            segments.append({"type": "reply", "data": reply_to})
        segments.append({"type": "text", "data": content})
        payload = {
            "message_info": {
                "platform": PLATFORM,
                "user_info": {
                    "user_id": USER_ID,
                    "user_nickname": self._user_name,
                },
                "group_info": None,
                "additional_config": {
                    "account_id": ACCOUNT_ID,
                    "platform_io_target_user_id": USER_ID,
                },
            },
            "message_segment": (
                {"type": "seglist", "data": segments} if reply_to else {"type": "text", "data": content}
            ),
            "raw_message": content,
            "message_id": message_id or f"android_{uuid4().hex}",
        }
        await self._chat_bot.message_process(payload)

    async def notify_event(self, text: str) -> None:
        """宿主事件作为内部任务注入：走 proactive 轮次，不经过消息门控，也不冒充用户消息。"""
        content = text.strip()
        if not content:
            raise ValueError("事件内容不能为空")
        await self.start()

        from src.chat.heart_flow.heartflow_manager import heartflow_manager
        from src.common.utils.utils_session import SessionUtils

        session_id = SessionUtils.calculate_session_id(
            PLATFORM,
            user_id=USER_ID,
            account_id=ACCOUNT_ID,
        )
        chat = await heartflow_manager.get_or_create_heartflow_chat(session_id)
        chat.enqueue_internal_task(
            source_kind="coda_host_event",
            text=content,
            reason="Coding Agent 事件",
        )

    async def stop(self) -> None:
        """停止主链后台任务并释放本地驱动。

        每一步各自兜住异常：任一步失败也要把后面的清理跑完，
        否则 driver 留在 platform io 里，下次 start 会重复注册同一 id。
        """

        # 即便还没置 _started，也要等正在进行的 start 完成后再判断。
        async with _lifecycle_lock():
            await self._stop_owner_locked()

    async def _stop_owner_locked(self) -> None:
        # 屏障属于旧实例而不是发起交接的等待者。即使 B.start 被取消，C 也只能
        # 等同一次 A.stop；不能看见 _started=False 就重新注册 android.local。
        thread = self._bridge_thread
        if thread is threading.current_thread():
            thread = None
        if self._teardown is None:
            if not self._started:
                return
            owner = self._owner_loop
            if owner is None or not owner.is_running():
                raise RuntimeError("MaiBot Lite 所属事件循环不可用")
            # 仅桥拥有的循环随跨循环交接退出，不能停止外部调用方自己的循环。
            if thread is not None and not _begin_retirement(thread):
                raise RuntimeError("MaiBot Lite 事件循环正在关闭")
            self._teardown = asyncio.run_coroutine_threadsafe(self._stop_locked(), owner)
            if thread is not None:
                self._teardown.add_done_callback(lambda _: owner.call_soon_threadsafe(owner.stop))
        waiter = asyncio.wrap_future(self._teardown)
        try:
            async with asyncio.timeout(_STOP_TIMEOUT_SECONDS):
                await asyncio.shield(waiter)
        except (asyncio.CancelledError, TimeoutError):
            # 等待者离开后也要消费本地包装 Future 的异常；原始结果仍由旧实例持有。
            waiter.add_done_callback(lambda done: None if done.cancelled() else done.exception())
            raise
        if thread is not None:
            await asyncio.to_thread(thread.join, _STOP_TIMEOUT_SECONDS)
            if thread.is_alive():
                raise TimeoutError("MaiBot Lite 事件循环未能按时退出")

    async def _stop_locked(self) -> None:
        if not self._started:
            return
        global _ACTIVE_RUNTIME
        self._started = False
        from src.chat.heart_flow.heartflow_manager import heartflow_manager
        from src.platform_io import get_platform_io_manager

        # 旧实例的异步 stop 可能晚于新实例的 start（#119）。
        # heartflow_manager 与 platform io 都是模块级单例，无条件 shutdown
        # 会把新实例刚建立的会话链路一起关掉，表现为 Bot 又不回话且没有日志。
        # 所有权判定与全局 teardown 都进锁（OCR #824）：锁外读指针时新
        # start 可能正在赋值，判成 owns 后 await 间隙指针易主，全局
        # teardown 会拆掉新实例。持锁期间新 start 进不来，天然串行。
        owns_globals = _ACTIVE_RUNTIME is self or _ACTIVE_RUNTIME is None

        # 第三个元素标明该步骤是否只影响本实例（OCR low #832）：
        # 原来用 label 字符串做判定，改文案或增删步骤时会静默改变释放范围。
        steps = (
            ("heartflow shutdown", heartflow_manager.shutdown, False),
            ("remove android driver", lambda: get_platform_io_manager().remove_driver("android.local"), False),
            ("stop platform io", get_platform_io_manager().stop, False),
            ("stop hook dispatcher", self._plugin_manager._hook_dispatcher.stop, True),
        )
        failures: List[str] = []
        draining: List[asyncio.Task[Any]] = []
        step_timeout = _STOP_TIMEOUT_SECONDS / (len(steps) + 1)
        cancelled = timed_out = False
        for label, step, instance_local in steps:
            # 不是当前活动实例时，只停自己的 hook dispatcher，不动全局单例。
            if not owns_globals and not instance_local:
                continue
            try:
                # 给后续每一步留出时间；外层超时取消也不能跳过驱动和监听器的释放。
                task = asyncio.create_task(step())
                try:
                    async with asyncio.timeout(step_timeout):
                        await asyncio.shield(task)
                finally:
                    if not task.done():
                        task.cancel()
                        draining.append(task)
            except asyncio.CancelledError:
                cancelled = True
            except TimeoutError:
                timed_out = True
                failures.append(f"{label}: timeout")
            except Exception as exc:  # noqa: BLE001 - 清理阶段要把异常汇总而不是中断后续清理
                failures.append(f"{label}: {exc}")
        self._driver = None
        # 拖延响应取消的步骤不能拦住后续清理，也不能越过交接屏障去动新实例。
        try:
            if draining:
                # 仅即将退出的桥有线程退出屏障。给取消处理留最后一份预算；
                # 外部循环则必须等任务真正结束。
                with _LIFECYCLE_GUARD:
                    retiring = self._bridge_thread in _RETIRING_THREADS
                drain = asyncio.gather(*draining, return_exceptions=True)
                if retiring:
                    await asyncio.wait([drain], timeout=step_timeout)
                    # Runner 和启动回滚的取消可能在任务恢复前合并，只收到一次
                    # CancelledError。宽限期后再取消仍然挂起的步骤。
                    for task in draining:
                        if not task.done():
                            task.cancel()
                else:
                    await drain
        finally:
            # 关停结束就要把入口重新打开：管理器是单例，退出 Bot 页只是停一次运行时，
            # 下一次进入必须还能创建会话。这里放在最后，避免和 reset() 抢时序。
            self._stopping = False
            if _ACTIVE_RUNTIME is self:
                _ACTIVE_RUNTIME = None
        if cancelled:
            raise asyncio.CancelledError
        if failures:
            error = TimeoutError if timed_out else RuntimeError
            raise error("停止 MaiBot Lite 时出错：" + "；".join(failures))


class LiteRuntimeBridge:
    """供 Kotlin 调用的同步外观；Python 异步主链在专用守护线程运行。"""

    def __init__(
        self,
        instance_dir: str,
        on_message: MessageListener,
        on_error: Optional[ErrorListener] = None,
        user_name: str = "你",
        nickname: str = "麦麦",
    ) -> None:
        _check_retired_threads()
        self._on_error = on_error
        self._runtime = LiteRuntime(
            Path(instance_dir),
            on_message=on_message,
            on_error=on_error,
            user_name=user_name,
            nickname=nickname,
        )
        self._ready = threading.Event()
        self._startup_guard = threading.Lock()
        self._startup_state = "starting"
        self._failure: Optional[BaseException] = None
        self._loop: Optional[asyncio.AbstractEventLoop] = None
        self._thread = threading.Thread(target=self._run, name="MaiBotLite", daemon=True)
        self._runtime._bridge_thread = self._thread
        self._thread.start()
        if not self._ready.wait(_STARTUP_TIMEOUT_SECONDS):
            state, failure = self._abandon_startup()
            if state == "ready":
                return
            if state == "failed" and failure is not None:
                raise RuntimeError("MaiBot Lite 事件循环启动失败") from failure
            raise TimeoutError(
                f"MaiBot Lite 事件循环启动超时（预算 {_STARTUP_TIMEOUT_SECONDS:g} 秒）"
            )
        with self._startup_guard:
            state = self._startup_state
            failure = self._failure
        if state == "failed" and failure is not None:
            raise RuntimeError("MaiBot Lite 事件循环启动失败") from failure
        if state != "ready":
            # The event can only be signalled by a terminal state. Keep this branch
            # defensive so a future change cannot expose an uninitialized loop.
            state, failure = self._abandon_startup()
            if state == "failed" and failure is not None:
                raise RuntimeError("MaiBot Lite 事件循环启动失败") from failure
            raise TimeoutError("MaiBot Lite 事件循环启动未完成")

    def _request_startup_stop(self) -> None:
        # A timeout can happen before Runner.get_loop() publishes a loop. Never
        # dereference an unset loop; the late starter checks the state itself.
        with self._startup_guard:
            loop = self._loop
        if loop is None or loop.is_closed():
            return
        try:
            loop.call_soon_threadsafe(loop.stop)
        except RuntimeError:
            # Runner may have closed the loop while the timeout was requesting stop.
            return

    def _abandon_startup(self) -> tuple[str, Optional[BaseException]]:
        with self._startup_guard:
            if self._startup_state == "starting":
                self._startup_state = "abandoned"
            state = self._startup_state
            failure = self._failure
        if state == "abandoned":
            # Keep the thread in the retirement barrier until it has really exited.
            _begin_retirement(self._thread)
            self._request_startup_stop()
        return state, failure

    def _mark_ready(self) -> None:
        with self._startup_guard:
            if self._startup_state != "starting":
                abandoned = self._startup_state == "abandoned"
            else:
                self._startup_state = "ready"
                abandoned = False
                self._ready.set()
        if abandoned:
            # The callback arrived after the caller abandoned construction. It must
            # stop its own loop rather than entering an orphaned run_forever.
            loop = self._loop
            if loop is not None:
                loop.stop()

    def _publish_failure(self, failure: BaseException) -> None:
        with self._startup_guard:
            self._failure = failure
            if self._startup_state == "starting":
                self._startup_state = "failed"
                signal = True
            else:
                signal = False
        if signal:
            self._ready.set()

    def _run(self) -> None:
        try:
            # 超时后仍需让在途协程执行取消清理（包括释放交接锁），不能直接丢弃任务。
            # Runner 等待默认执行器有时限。由守护线程在 Runner 退出后等到所有
            # to_thread 工作真正结束，再开放交接；调用方的 join 仍然有超时。
            with ThreadPoolExecutor(thread_name_prefix="asyncio") as executor, asyncio.Runner() as runner:
                loop = runner.get_loop()
                with self._startup_guard:
                    self._loop = loop
                    abandoned = self._startup_state == "abandoned"
                if abandoned:
                    return
                loop.set_default_executor(executor)
                with self._startup_guard:
                    abandoned = self._startup_state == "abandoned"
                if abandoned:
                    return
                loop.call_soon(self._mark_ready)
                with self._startup_guard:
                    abandoned = self._startup_state == "abandoned"
                if abandoned:
                    self._request_startup_stop()
                    return
                loop.run_forever()
        except BaseException as exc:
            self._publish_failure(exc)

    def _ensure_running(self) -> None:
        with _LIFECYCLE_GUARD:
            loop = self._loop
            if (
                self._thread in _RETIRING_THREADS
                or self._failure is not None
                or loop is None
                or not loop.is_running()
            ):
                raise RuntimeError("MaiBot Lite 事件循环已停止") from self._failure

    def send(self, text: str, reply_to: str = "", message_id: str = "") -> str:
        """提交一条消息；reply_to 非空时按标准 reply 段引用原消息。"""
        self._ensure_running()
        future = asyncio.run_coroutine_threadsafe(
            self._runtime.send(
                text,
                reply_to=reply_to or None,
                message_id=message_id or None,
            ),
            self._loop,
        )
        future.add_done_callback(self._report_failure)
        return "accepted"

    def notify_event(self, text: str) -> str:
        """宿主事件走 proactive 轮次，不经过消息门控。"""
        self._ensure_running()
        future = asyncio.run_coroutine_threadsafe(self._runtime.notify_event(text), self._loop)
        future.add_done_callback(self._report_failure)
        return "accepted"

    def _report_failure(self, future: Future[None]) -> None:
        if future.cancelled() or self._on_error is None:
            return
        error = future.exception()
        if error is not None:
            self._on_error(str(error))

    def is_terminated(self) -> bool:
        return not self._thread.is_alive()

    async def _shutdown(self) -> None:
        async with asyncio.timeout(_STOP_TIMEOUT_SECONDS):
            await self._runtime.stop()

    def close(self) -> None:
        if self.is_terminated():
            return
        with self._startup_guard:
            loop = self._loop
        try:
            if _begin_retirement(self._thread) and loop is not None and loop.is_running():
                # 同步等待超时不能直接停循环：先让所属循环执行清理，再由它自己退出。
                future = asyncio.run_coroutine_threadsafe(self._shutdown(), loop)
                future.add_done_callback(lambda _: loop.call_soon_threadsafe(loop.stop))
                future.result(timeout=_STOP_TIMEOUT_SECONDS)
        finally:
            self._thread.join(timeout=_STOP_TIMEOUT_SECONDS)
            if not self.is_terminated():
                raise TimeoutError("MaiBot Lite 事件循环未能按时退出")
