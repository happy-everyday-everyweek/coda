"""Android 宿主桥把聊天偏好写进内核配置的边界（#1102 B1/B3/B2）。"""

from types import SimpleNamespace

from src.lite_android_bridge import _apply_chat_preferences, _default_reply_style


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
