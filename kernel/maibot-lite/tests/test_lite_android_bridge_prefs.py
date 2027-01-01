"""Android 宿主桥把聊天偏好写进内核配置的边界（#1102 B1/B3/B2）。"""

from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock

import sys

import pytest

from src.lite_android_bridge import _apply_chat_preferences, _apply_log_level, _default_reply_style


def _config() -> SimpleNamespace:
    return SimpleNamespace(
        chat=SimpleNamespace(
            max_private_context_size=60,
            reply_timing=SimpleNamespace(private_reply_paused=False),
        ),
        personality=SimpleNamespace(reply_style="内核默认口吻"),
    )


def test_applies_all_three_preferences() -> None:
    config = _config()

    _apply_chat_preferences(config, 25, "简短一点，别用比喻", True)

    assert config.chat.max_private_context_size == 25
    assert config.personality.reply_style == "简短一点，别用比喻"
    assert config.chat.reply_timing.private_reply_paused is True


def test_blank_reply_style_restores_kernel_default() -> None:
    """global_config 是进程级单例，清空口吻必须真的回到默认值。"""

    config = _config()
    config.personality.reply_style = "上次写的自定义风格"

    _apply_chat_preferences(config, 60, "   ", False)

    assert config.personality.reply_style != "上次写的自定义风格"
    assert config.personality.reply_style == _default_reply_style()


def test_oversized_context_size_is_clamped_to_max() -> None:
    config = _config()

    _apply_chat_preferences(config, 9999, "", False)

    assert config.chat.max_private_context_size == 500


def test_invalid_context_size_falls_back_to_existing_value() -> None:
    config = _config()

    _apply_chat_preferences(config, "不是数字", "", False)  # type: ignore[arg-type]

    assert config.chat.max_private_context_size == 60


def test_non_positive_context_size_is_clamped_to_one() -> None:
    config = _config()

    _apply_chat_preferences(config, 0, "", False)

    assert config.chat.max_private_context_size == 1


def _log_config() -> SimpleNamespace:
    return SimpleNamespace(
        log=SimpleNamespace(log_level="INFO", console_log_level="INFO", file_log_level="INFO"),
    )


def test_debug_log_switch_raises_levels() -> None:
    """#1102 B4：排障开关打开时 log_level 与 console_log_level 都调到 DEBUG。"""

    config = _log_config()

    _apply_log_level(config, True)

    assert config.log.log_level == "DEBUG"
    assert config.log.console_log_level == "DEBUG"
    assert config.log.file_log_level == "DEBUG"


def test_debug_log_switch_off_restores_info() -> None:
    """关掉开关必须真的回到 INFO，而不是沿用上次写的 DEBUG。"""

    config = _log_config()
    config.log.log_level = "DEBUG"
    config.log.console_log_level = "DEBUG"
    config.log.file_log_level = "DEBUG"

    _apply_log_level(config, False)

    assert config.log.log_level == "INFO"
    assert config.log.console_log_level == "INFO"
    assert config.log.file_log_level == "INFO"


def test_constructor_failure_does_not_publish_host(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    from src import lite_android_bridge, lite_coding_tool

    monkeypatch.chdir(tmp_path)
    monkeypatch.setenv("MAIBOT_INSTANCE_DIR", str(tmp_path))
    config = _config()
    config.bot = SimpleNamespace()
    monkeypatch.setitem(sys.modules, "src.config.config", SimpleNamespace(global_config=config))
    monkeypatch.setattr(lite_android_bridge, "_write_model_config", Mock())
    monkeypatch.setattr(lite_android_bridge, "_apply_log_level", Mock())
    monkeypatch.setattr(lite_android_bridge, "_AndroidBotBridge", Mock(side_effect=RuntimeError("startup failed")))
    publish = Mock()
    monkeypatch.setattr(lite_coding_tool, "configure_host_controller", publish)

    with pytest.raises(RuntimeError, match="startup failed"):
        lite_android_bridge.create_bridge(str(tmp_path), object(), "bot", "user", "persona", "", "{}", "{}")

    publish.assert_not_called()
