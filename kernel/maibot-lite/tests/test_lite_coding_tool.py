"""规划模型的 Coding Agent 控制边界测试。"""

from types import SimpleNamespace

import json

import pytest

from src.lite_coding_tool import configure_host_controller, get_provider


class _Host:
    def __init__(self) -> None:
        self.calls = []

    def controlSession(self, action: str, text: str, session_id: str) -> str:
        self.calls.append((action, text, session_id))
        return json.dumps({"ok": True, "message": "完成"})

    def readFile(self, path: str) -> str:
        return json.dumps({"ok": True, "content": f"file:{path}"})

    def runTerminal(self, command: str, timeout_seconds: int) -> str:
        return json.dumps({"ok": True, "output": f"run:{command}:{timeout_seconds}"})


@pytest.mark.asyncio
async def test_coding_agent_tool_is_hidden_without_host() -> None:
    configure_host_controller(None)
    assert await get_provider().list_tools() == []


@pytest.mark.asyncio
async def test_coding_agent_tool_passes_session_id_to_host() -> None:
    host = _Host()
    configure_host_controller(host)
    provider = get_provider()
    invocation = SimpleNamespace(
        tool_name="coding_agent",
        arguments={"action": "send", "text": "修复构建", "session_id": "session-1"},
    )

    result = await provider.invoke(invocation)

    assert result.success
    assert host.calls == [("send", "修复构建", "session-1")]
    configure_host_controller(None)


@pytest.mark.asyncio
async def test_context_tools_are_limited_to_context_and_verification() -> None:
    configure_host_controller(_Host())
    provider = get_provider()
    specs = {spec.name: spec for spec in await provider.list_tools()}
    assert "不是用来替用户完成任务" in specs["context_read_file"].description
    assert "不得用它直接替用户完成开发任务" in specs["context_run_terminal"].description

    read_result = await provider.invoke(
        SimpleNamespace(tool_name="context_read_file", arguments={"path": "/tmp/a.py"})
    )
    command_result = await provider.invoke(
        SimpleNamespace(
            tool_name="context_run_terminal",
            arguments={"command": "git diff", "timeout_seconds": 10},
        )
    )
    assert read_result.content == "file:/tmp/a.py"
    assert command_result.content == "run:git diff:10"
    configure_host_controller(None)


@pytest.mark.asyncio
async def test_context_run_terminal_rejects_writes() -> None:
    """只读白名单必须真正拦住写操作与命令串联，而不只是提示词约束。"""

    host = _Host()
    configure_host_controller(host)
    provider = get_provider()
    for command in (
        "git clean -fdx",
        "sed -i s/a/b/ f",
        "find . -delete",
        "sort -o out in",
        "ls\nrm -rf /",
        "rm -rf build",
        "git branch -D feature",
        "git tag -d v1",
        "rg --pre sh pattern",
    ):
        result = await provider.invoke(
            SimpleNamespace(tool_name="context_run_terminal", arguments={"command": command})
        )
        assert not result.success, command
        assert "只读检查" in (result.error_message or ""), command
    configure_host_controller(None)


class _PendingHost:
    """模拟 Kotlin 侧超时返回：动作已提交，但结果待定。"""

    def controlSession(self, action: str, text: str, session_id: str) -> str:
        return json.dumps({"ok": False, "pending": True, "message": "等待超时，已提交"})


class _FailingReadHost:
    def readFile(self, path: str) -> str:
        return json.dumps({"ok": False, "message": "文件不存在"})


class _TimeoutEchoHost:
    def __init__(self) -> None:
        self.timeouts = []

    def runTerminal(self, command: str, timeout_seconds: int) -> str:
        self.timeouts.append(timeout_seconds)
        return json.dumps({"ok": True, "output": "ok"})


class _StringOkHost:
    def readFile(self, path: str) -> str:
        return json.dumps({"ok": "false", "content": "不该出现"})


@pytest.mark.asyncio
async def test_pending_timeout_is_not_reported_as_hard_failure() -> None:
    """A1：超时报成硬失败会让规划模型重试同一动作，重复发任务（#157）。"""

    configure_host_controller(_PendingHost())
    provider = get_provider()
    invocation = SimpleNamespace(
        tool_name="coding_agent",
        arguments={"action": "send", "text": "发个任务", "session_id": "s-1"},
    )

    result = await provider.invoke(invocation)

    assert result.success is True
    assert "不要重试" in result.content
    configure_host_controller(None)


@pytest.mark.asyncio
async def test_read_file_failure_does_not_leak_error_into_content() -> None:
    """A4：失败文案塞进 content 会被当文件内容回灌给模型。"""

    configure_host_controller(_FailingReadHost())
    provider = get_provider()
    invocation = SimpleNamespace(tool_name="context_read_file", arguments={"path": "/nope"})

    result = await provider.invoke(invocation)

    assert result.success is False
    assert result.content == ""
    assert result.error_message == "文件不存在"
    configure_host_controller(None)


@pytest.mark.asyncio
async def test_terminal_timeout_tolerates_non_integer_argument() -> None:
    """C3：模型传 "30s" 一类的值不能抛 ValueError 被吞成通用错误。"""

    host = _TimeoutEchoHost()
    configure_host_controller(host)
    provider = get_provider()

    for raw, expected in (("30s", 30), ("45", 30), (None, 20), ("半分钟", 20), (7, 7)):
        invocation = SimpleNamespace(
            tool_name="context_run_terminal",
            arguments={"command": "ls", "timeout_seconds": raw},
        )
        result = await provider.invoke(invocation)
        assert result.success is True, raw

    # "45" 超过 spec 的 maximum 30，夹到 30（OCR 6 轮）。
    assert host.timeouts == [30, 30, 20, 20, 7]
    configure_host_controller(None)


@pytest.mark.asyncio
async def test_terminal_timeout_accumulates_compound_duration() -> None:
    """复合时长按单位累加：1m30s 是 90 秒，不能只取第一个或最后一个数字。

    取第一个会把 90 秒判成 1 秒、取最后一个判成 30 秒，分钟部分都丢了，
    命令会被提前杀掉（OCR 3/4 轮）。
    """

    host = _TimeoutEchoHost()
    configure_host_controller(host)
    provider = get_provider()

    for raw in ("1m30s", "2分钟45秒", "30s", "1h5m", "30 秒", "1分30秒", "2分", "0.5h", "1.5m"):
        invocation = SimpleNamespace(
            tool_name="context_run_terminal",
            arguments={"command": "ls", "timeout_seconds": raw},
        )
        result = await provider.invoke(invocation)
        assert result.success is True, raw

    # `_duration_seconds` 解析出 90/165/30/3900/30/90/120/1800/90，
    # `_timeout_seconds` 再按 spec 的 maximum 30 夹紧——除 30s / 30 秒 外都是 30。
    assert host.timeouts == [30, 30, 30, 30, 30, 30, 30, 30, 30]
    configure_host_controller(None)


def test_duration_seconds_parses_units() -> None:
    """直接测解析器（不经 spec 夹紧）：单位、小数、裸「分」、毫秒。"""

    from src.lite_coding_tool import _duration_seconds

    expected = {
        "30s": 30,
        "45": 45,
        "1m30s": 90,
        "2分钟45秒": 165,
        "1分30秒": 90,
        "2分": 120,
        "0.5h": 1800,
        "1.5m": 90,
        "30 秒": 30,
        "1h5m": 3900,
        "500ms": 1,
        "半分钟": None,
        "半5分钟": None,
        "1分半": None,
        "abc": None,
    }
    for raw, want in expected.items():
        assert _duration_seconds(raw) == want, raw


@pytest.mark.asyncio
async def test_string_ok_is_not_treated_as_success() -> None:
    """C4：字符串 "false" 不能被判成成功。"""

    configure_host_controller(_StringOkHost())
    provider = get_provider()
    invocation = SimpleNamespace(tool_name="context_read_file", arguments={"path": "/x"})

    result = await provider.invoke(invocation)

    assert result.success is False
    configure_host_controller(None)


class _PendingModelHost:
    """applySessionModel 等超时同样走 pendingResult。"""

    def selectModel(self, session_id: str, provider_id: str, model: str, level: str) -> str:
        return json.dumps({"ok": False, "pending": True, "message": "等待超时，已提交"})


class _FailingTerminalHost:
    def runTerminal(self, command: str, timeout_seconds: int) -> str:
        return json.dumps(
            {"ok": False, "output": "error TS2339: 属性不存在", "message": "退出码 2"}
        )


@pytest.mark.asyncio
async def test_model_select_pending_is_not_reported_as_hard_failure() -> None:
    """A1 同类：切模型超时同样不能报失败，否则规划模型会重复切。"""

    configure_host_controller(_PendingModelHost())
    provider = get_provider()
    invocation = SimpleNamespace(
        tool_name="model_select",
        arguments={"provider_id": "p", "model": "m"},
    )

    result = await provider.invoke(invocation)

    assert result.success is True
    assert "不要重试" in result.content
    configure_host_controller(None)


@pytest.mark.asyncio
async def test_terminal_failure_keeps_real_output() -> None:
    """命令失败时 output 是诊断信息，不能被一并清空。"""

    configure_host_controller(_FailingTerminalHost())
    provider = get_provider()
    invocation = SimpleNamespace(
        tool_name="context_run_terminal", arguments={"command": "cat build.log"}
    )

    result = await provider.invoke(invocation)

    assert result.success is False
    assert "error TS2339" in result.content
    assert result.error_message == "退出码 2"
    configure_host_controller(None)


@pytest.mark.asyncio
async def test_terminal_timeout_handles_non_finite_numbers() -> None:
    """json.loads 放行 NaN/Infinity；int(nan)/int(inf) 会抛异常落回通用错误。"""

    host = _TimeoutEchoHost()
    configure_host_controller(host)
    provider = get_provider()
    for raw in (float("nan"), float("inf"), float("-inf")):
        invocation = SimpleNamespace(
            tool_name="context_run_terminal",
            arguments={"command": "ls", "timeout_seconds": raw},
        )
        result = await provider.invoke(invocation)
        assert result.success is True, raw
    assert host.timeouts == [20, 20, 20]
    configure_host_controller(None)


@pytest.mark.asyncio
async def test_successful_result_has_str_error_message() -> None:
    """error_message 契约是 str（默认 ""），不能是 None。

    get_history_content() 在 content 为空时会无条件调 self.error_message.strip()，
    传 None 会 AttributeError（OCR high）。
    """

    configure_host_controller(_TimeoutEchoHost())
    provider = get_provider()
    invocation = SimpleNamespace(
        tool_name="context_run_terminal",
        arguments={"command": "ls"},
    )
    result = await provider.invoke(invocation)

    assert isinstance(result.error_message, str)
    assert result.error_message == ""
    configure_host_controller(None)


@pytest.mark.asyncio
async def test_pending_result_has_str_error_message() -> None:
    configure_host_controller(_PendingHost())
    provider = get_provider()
    invocation = SimpleNamespace(
        tool_name="coding_agent",
        arguments={"action": "send", "text": "做点什么"},
    )
    result = await provider.invoke(invocation)

    assert result.success is True
    assert isinstance(result.error_message, str)
    configure_host_controller(None)
