"""Android 宿主桥：先写模型配置，再加载 MaiBot 业务模块。"""

from pathlib import Path
from typing import Any, Dict

import json
import logging
import os


def _toml_string(value: str) -> str:
    return json.dumps(value, ensure_ascii=False)


def _client_type(item: Dict[str, Any]) -> str:
    """把宿主的 api_type 映射成内核的 client_type（#34）。

    不传该字段时按 openai 处理，兼容旧版宿主。未知协议显式返回 unsupported，
    让上层给出可读失败，而不是伪装成 openai 再拿一个难以理解的 400。
    """

    raw = str(item.get("api_type") or "").strip().lower()
    if not raw:
        return "openai"
    # responses 必须先判（#796）：`startswith("openai")` 会把 openai-responses
    # 悄悄降级成普通 openai，两种协议的请求体完全不同。
    if "responses" in raw:
        return "openai_responses"
    if raw.startswith("openai"):
        return "openai"
    if raw.startswith("gemini"):
        return "gemini"
    # 这个 lite 内核**没有注册 anthropic 客户端**（#796）：
    # client_registry 只有 openai / openai_responses / gemini。
    # 映射成 "anthropic" 会在运行期抛 KeyError，比早报 unsupported 更难排查。
    # Anthropic 供应商需要经 OpenAI 兼容网关接入，宿主侧应把 api_type 填 openai。
    return "unsupported"


def _auth_fields(item: Dict[str, Any]) -> Dict[str, str]:
    """鉴权头随协议与凭据来源变化（#34）。

    OAuth 供应商的凭据在本地网关，api_key 为空；这时不能再带
    `Authorization: Bearer`（空令牌会被上游直接拒绝）。
    """

    # 按**原始 api_type** 判鉴权形状，不看 _client_type（#796）：
    # anthropic 现在映射为 unsupported（内核没有对应客户端），
    # 但经 OpenAI 兼容网关接入时仍需要 x-api-key 这个头形状。
    raw = str(item.get("api_type") or "").strip().lower()
    has_key = bool(str(item.get("api_key") or "").strip())
    if not has_key:
        return {
            "auth_type": "none",
            "auth_header_name": "Authorization",
            "auth_header_prefix": "",
            "auth_query_name": "api_key",
        }
    if raw.startswith("anthropic"):
        return {
            "auth_type": "header",
            "auth_header_name": "x-api-key",
            "auth_header_prefix": "",
            "auth_query_name": "api_key",
        }
    return {
        "auth_type": "bearer",
        "auth_header_name": "Authorization",
        "auth_header_prefix": "Bearer",
        "auth_query_name": "api_key",
    }


def _write_model_config(root: Path, planner: Dict[str, Any], reply: Dict[str, Any]) -> None:
    """生成只属于 Personal Agent 的模型配置，不读取 Coda 的 Coding Agent 配置。"""

    config_dir = root / "config"
    config_dir.mkdir(parents=True, exist_ok=True)
    planner_provider = f"{planner['name']} · 规划"
    reply_provider = f"{reply['name']} · 回复"
    lines = [
        "[inner]",
        'version = "1.17.24"',
        "",
        "[web]",
        "preview_chars = 4000",
        "services = {}",
        "",
    ]
    for provider_name, item in ((planner_provider, planner), (reply_provider, reply)):
        auth = _auth_fields(item)
        lines.extend(
            [
                "[[api_providers]]",
                f"name = {_toml_string(provider_name)}",
                f"base_url = {_toml_string(item['base_url'])}",
                f"api_key = {_toml_string(item['api_key'])}",
                f"client_type = {_toml_string(_client_type(item))}",
                f"auth_type = {_toml_string(auth['auth_type'])}",
                f"auth_header_name = {_toml_string(auth['auth_header_name'])}",
                f"auth_header_prefix = {_toml_string(auth['auth_header_prefix'])}",
                f"auth_query_name = {_toml_string(auth['auth_query_name'])}",
                "default_headers = {}",
                "default_query = {}",
                'model_list_endpoint = "/models"',
                'reasoning_parse_mode = "auto"',
                'tool_argument_parse_mode = "auto"',
                "max_retry = 2",
                "timeout = 180",
                "retry_interval = 4",
                "",
            ]
        )
    for model_name, provider_name, item in (
        ("personal_planner", planner_provider, planner),
        ("personal_reply", reply_provider, reply),
    ):
        lines.extend(
            [
                "[[models]]",
                'model_type = "llm"',
                f"model_identifier = {_toml_string(item['model'])}",
                f"name = {_toml_string(model_name)}",
                f"api_provider = {_toml_string(provider_name)}",
                # 这里曾经写 max_context_size / supports_tool_call（#797）。
                # 两个键都不在 ModelInfo 的 schema 里，ConfigBase.from_dict 每次加载
                # 都把它们当冗余属性剥掉并打日志——那段「修复」是空操作。
                # 内核的真实情况：上下文预算是全局 chat.max_context_size（**消息条数**，
                # 默认 30），不是模型级的 token 窗口；工具能力也没有模型级开关。
                # 所以这里只写 ModelInfo 真正消费的字段，窗口与工具能力另行处理。
                # 曾经还有一段读输出上限写 max_tokens 的展开，宿主从不发这个键，
                # 永远是空操作，已删（#1102 A2）。
                "price_in = 0.0",
                "cache = false",
                "cache_price_in = 0.0",
                "price_out = 0.0",
                "price_periods = []",
                "send_temperature = true",
                "force_stream_mode = false",
                "visual = false",
                "extra_params = {}",
                "",
            ]
        )
    task_models = {
        "planner": ["personal_planner"],
        "replyer": ["personal_reply"],
        "memory": ["personal_reply"],
        "utils": ["personal_reply"],
        "learner": ["personal_reply"],
        "fast_model": ["personal_reply"],
        "emoji": ["personal_reply"],
        "vlm": [],
        "voice": [],
        "embedding": [],
        "image_embedding": [],
    }
    for task, models in task_models.items():
        lines.extend(
            [
                f"[model_task_config.{task}]",
                f"model_list = {json.dumps(models)}",
                "max_tokens = 8192",
                "temperature = 0.7",
                'selection_strategy = "sequential"',
                "hard_timeout = 180.0",
                "",
            ]
        )
    (config_dir / "model_config.toml").write_text("\n".join(lines), encoding="utf-8")


class _AndroidBotBridge:
    def __init__(
        self,
        instance_dir: str,
        host: Any,
        nickname: str,
        user_name: str,
        persona: str,
        user_about: str,
    ) -> None:
        from src.lite_runtime import LiteRuntimeBridge
        # 记下注入方身份：close 时只有自己仍是当前注入方才能清空全局控制器。
        self._host = host
        def on_message(payload: Dict[str, str]) -> None:
            host.onMessage(str(payload.get("id", "")), str(payload.get("text", "")))

        def on_error(message: str) -> None:
            host.onError(message)

        self._bridge = LiteRuntimeBridge(
            instance_dir,
            on_message,
            on_error,
            user_name=user_name,
            nickname=nickname,
        )

    def send(self, text: str, reply_to: str = "", message_id: str = "") -> str:
        return self._bridge.send(text, reply_to=reply_to, message_id=message_id)

    def notify_event(self, text: str) -> str:
        """把宿主事件作为一条消息送进内核，触发规划轮次。"""
        return self._bridge.notify_event(text)

    def is_terminated(self) -> bool:
        return self._bridge.is_terminated()

    def close(self) -> None:
        from src.lite_coding_tool import configure_host_controller, get_host_controller

        try:
            self._bridge.close()
        finally:
            # 先关运行时再清控制器；且只清自己注入的那份。
            # 旧运行时的 close 可能晚于新运行时的创建（Kotlin 侧异步关闭），
            # 无条件置 None 会让新运行时的 Coding Agent 工具全部消失。
            if get_host_controller() is self._host:
                configure_host_controller(None)



# 与宿主 `CodaBotContextSize` 保持一致的兜底范围。
_MIN_CONTEXT_SIZE = 1
_MAX_CONTEXT_SIZE = 500


def _apply_chat_preferences(
    config: Any,
    private_context_size: int,
    reply_style: str,
    private_reply_paused: bool,
) -> None:
    """把宿主的聊天偏好写进内核配置（#1102 B1/B3/B2）。

    这三项以前写死成内核默认，用户填的人设管不到说话风格与上下文长度。
    私聊走 `max_private_context_size`（`maisaka/runtime.py` 按 `is_group_session`
    选），群聊的 `max_context_size` 不适用于 Coda Bot。

    `reply_style` 留空时回到内核默认风格；给的值不合法时也不能把配置写坏。
    """

    try:
        # 上下限与宿主 `CodaBotContextSize` 对齐：这里只做兜底，越界取边界值
        # 而不是把超大数字写进内核配置。
        config.chat.max_private_context_size = min(
            _MAX_CONTEXT_SIZE,
            max(_MIN_CONTEXT_SIZE, int(private_context_size)),
        )
    except (TypeError, ValueError):
        pass
    if isinstance(reply_style, str) and reply_style.strip():
        config.personality.reply_style = reply_style.strip()
    else:
        # global_config 是**进程级单例**，重建桥时只 reload model 作用域，
        # 上一次写进去的自定义风格仍留在内存里。「留空」必须显式回填内核默认，
        # 否则用户清空口吻后仍然沿用旧风格（OCR 2 轮）。
        config.personality.reply_style = _default_reply_style()
    config.chat.reply_timing.private_reply_paused = bool(private_reply_paused)


def _default_reply_style() -> str:
    """内核 schema 里 `personality.reply_style` 的默认值。"""

    from src.config.official_configs import PersonalityConfig

    return str(PersonalityConfig.model_fields["reply_style"].default)


def _apply_log_level(config: Any, debug: bool) -> None:
    """把宿主的内核日志级别开关写进内核配置（#1102 B4）。

    开 = DEBUG（排障用），关 = INFO（默认）。内核 logger 在模块导入时就把
    `LOG_CONFIG` 读进内存并给 handler 定级，只改 pydantic 配置不会立刻生效，
    所以这里同时更新 `LOG_CONFIG` 与已建好的控制台、文件两个 handler 级别。

    只调 `log.log_level` 是不够的：`console_log_level` / `file_log_level` 都在
    配置里有各自的默认值，`log_level` 只是「向下兼容」的兜底值，永远轮不到
    它决定级别（`common/logger.py`）。
    """

    level = "DEBUG" if debug else "INFO"
    config.log.log_level = level
    config.log.console_log_level = level
    config.log.file_log_level = level
    try:
        from src.common import logger as kernel_logger
    except Exception:  # pragma: no cover - 内核未装载时只写配置
        return
    kernel_logger.LOG_CONFIG["log_level"] = level
    kernel_logger.LOG_CONFIG["console_log_level"] = level
    kernel_logger.LOG_CONFIG["file_log_level"] = level
    level_num = getattr(logging, level, logging.INFO)
    kernel_logger.get_console_handler().setLevel(level_num)
    # 排障要看的是实例目录 logs/ 下的文件日志，所以文件 handler 也得跟着调，
    # 否则开关只影响控制台，落盘文件仍按内核默认（file_log_level 默认 DEBUG）。
    kernel_logger.get_file_handler().setLevel(level_num)
    kernel_logger.configure_third_party_loggers()


def create_bridge(
    instance_dir: str,
    host: Any,
    nickname: str,
    user_name: str,
    persona: str,
    user_about: str,
    planner_json: str,
    reply_json: str,
    private_context_size: int = 60,
    reply_style: str = "",
    private_reply_paused: bool = False,
    kernel_debug_log: bool = False,
) -> _AndroidBotBridge:
    """供 Chaquopy 调用的入口；模型配置必须在导入 src 前落盘。"""

    planner = json.loads(planner_json)
    reply = json.loads(reply_json)
    root = Path(instance_dir).expanduser().resolve()
    root.mkdir(parents=True, exist_ok=True)
    # Python 进程的 cwd 是宿主启动目录（Android 上通常是只读的 /）。
    # src.common.logger 等模块用相对路径 Path("logs") 落盘，不切到可写实例目录
    # 会直接抛 OSError: [Errno 30] Read-only file system: 'logs'。
    os.chdir(root)
    Path("logs").mkdir(parents=True, exist_ok=True)
    os.environ["MAIBOT_INSTANCE_DIR"] = str(root)
    _write_model_config(root, planner, reply)

    from src.config.config import global_config
    from src.lite_coding_tool import configure_host_controller

    global_config.bot.nickname = nickname
    global_config.personality.personality = (
        persona
        + "\n你可以使用这些宿主工具：session_list 查看本机 Coding Agent 会话并拿到 session_id；"
        "coding_agent 新建会话、向任意会话发送任务、停止生成或关闭会话；"
        "model_list 与 model_select 查看并切换指定 Coding Agent 会话的模型，不改变 Personal Agent 的模型；"
        "context_read_file 读取附件或工作区文件的内容；"
        "context_run_terminal 在 Coding Agent 的 Linux 环境里执行命令，用于复核成果。"
        "读取文件与执行终端是两个不同工具，不要互相替代。"
        "这些工具都不是替用户直接完成工作的工具，需要交付代码时应规划并控制 Coding Agent 完成。"
    )
    global_config.personality.behavior_style = persona
    _apply_chat_preferences(global_config, private_context_size, reply_style, private_reply_paused)
    _apply_log_level(global_config, kernel_debug_log)
    if user_about.strip():
        global_config.personality.personality += f"\n你正在和{user_name}相处。关于对方：{user_about.strip()}"
    bridge = _AndroidBotBridge(str(root), host, nickname, user_name, persona, user_about)
    configure_host_controller(host)
    return bridge


def create_android_bridge(
    instance_dir: str,
    host: Any,
    nickname: str,
    user_name: str,
    persona: str,
    user_about: str,
    planner_json: str,
    reply_json: str,
    private_context_size: int = 60,
    reply_style: str = "",
    private_reply_paused: bool = False,
    kernel_debug_log: bool = False,
) -> _AndroidBotBridge:
    return create_bridge(
        instance_dir,
        host,
        nickname,
        user_name,
        persona,
        user_about,
        planner_json,
        reply_json,
        private_context_size,
        reply_style,
        private_reply_paused,
        kernel_debug_log,
    )
