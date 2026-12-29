package com.coda.mobileui.ui

import com.coda.mobileui.core.ZMessage
import com.coda.mobileui.core.ZPart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 主界面加载指示器的活动推导（#1137：六态 corner-dots 替换 3x3 点阵加载器）。
 *
 * `MainChatPage.kt` 里的纯函数 [cornerDotsActivityForTurn] 决定「思考块」与「正在生成…」行
 * 上 corner-dots 显示哪个语义状态：流式期间跟着当前回合正在执行的工具走，没有正在执行的
 * 工具就是 THINK（思考中）。加上一条源码守卫，确认页面已换用 [CornerDots]、旧
 * LatticeLoader 不再出现。
 */
class CornerDotsActivityTest {
    // ------------------------------------------------------------ 构造助手

    private fun userMessage(text: String = "你好"): ZMessage =
        ZMessage("u-${nextId++}", "user").apply {
            parts += ZPart.Text(text)
        }

    private fun assistantMessage(vararg parts: ZPart): ZMessage =
        ZMessage("a-${nextId++}", "assistant").apply {
            this.parts += parts
        }

    private fun tool(
        name: String,
        status: String = "running",
        callId: String = "call-${nextId++}",
    ): ZPart.ToolPart =
        ZPart.ToolPart(
            callId = callId,
            tool = name,
            status = status,
            input = "{}",
            output = null,
            title = null,
            durationMs = null,
        )

    private var nextId = 0

    // ------------------------------------------------------------ 纯逻辑

    @Test
    fun stoppedTurnHasNoActivityEvenWithRunningTool() {
        val messages =
            listOf(
                userMessage(),
                assistantMessage(tool("Read", status = "running")),
            )
        assertNull(cornerDotsActivityForTurn(messages, running = false))
        assertNull(cornerDotsActivityForTurn(emptyList(), running = false))
    }

    @Test
    fun runningWithoutToolsThinks() {
        val messages =
            listOf(
                userMessage(),
                assistantMessage(ZPart.Text("段落"), ZPart.Reasoning("想一想")),
            )
        assertEquals(CornerDotsState.THINK, cornerDotsActivityForTurn(messages, running = true)?.state)
        assertEquals(CornerDotsState.THINK, cornerDotsActivityForTurn(emptyList(), running = true)?.state)
    }

    @Test
    fun runningReadToolIsRead() {
        val readTools = listOf("Read", "read", "read_file", "dump_ui", "screenshot", "context_read_file")
        readTools.forEach { name ->
            val messages =
                listOf(
                    userMessage(),
                    assistantMessage(tool(name, status = "running")),
                )
            assertEquals("工具 $name 应映射为 READ", CornerDotsState.READ, cornerDotsActivityForTurn(messages, running = true)?.state)
        }
    }

    @Test
    fun runningWriteToolIsWrite() {
        val writeTools = listOf("Write", "Edit", "write", "edit", "applypatch", "write_file", "edit_file")
        writeTools.forEach { name ->
            val messages =
                listOf(
                    userMessage(),
                    assistantMessage(tool(name, status = "running")),
                )
            assertEquals("工具 $name 应映射为 WRITE", CornerDotsState.WRITE, cornerDotsActivityForTurn(messages, running = true)?.state)
        }
    }

    @Test
    fun runningBashToolIsCode() {
        val messages =
            listOf(
                userMessage(),
                assistantMessage(tool("Bash", status = "running")),
            )
        assertEquals(CornerDotsState.CODE, cornerDotsActivityForTurn(messages, running = true)?.state)
    }

    @Test
    fun runningSearchToolsAreSearch() {
        val searchTools = listOf("Grep", "Glob", "WebSearch", "WebFetch", "grep", "web_search")
        searchTools.forEach { name ->
            val messages =
                listOf(
                    userMessage(),
                    assistantMessage(tool(name, status = "running")),
                )
            assertEquals("工具 $name 应映射为 SEARCH", CornerDotsState.SEARCH, cornerDotsActivityForTurn(messages, running = true)?.state)
        }
    }

    @Test
    fun unknownToolFallsBackToCode() {
        val messages =
            listOf(
                userMessage(),
                assistantMessage(tool("Foo", status = "running")),
            )
        assertEquals(CornerDotsState.CODE, cornerDotsActivityForTurn(messages, running = true)?.state)
    }

    @Test
    fun completedAndFailedToolsAreIgnored() {
        val messages =
            listOf(
                userMessage(),
                assistantMessage(
                    tool("Read", status = "success"),
                    tool("Write", status = "error"),
                    tool("Grep", status = "completed"),
                ),
            )
        assertEquals(CornerDotsState.THINK, cornerDotsActivityForTurn(messages, running = true)?.state)
        // 已完成工具之后又有在跑的工具时，落在后者对应的状态上。
        val mixed =
            listOf(
                userMessage(),
                assistantMessage(
                    tool("Read", status = "success"),
                    tool("Write", status = "error"),
                    tool("Bash", status = "running"),
                ),
            )
        assertEquals(CornerDotsState.CODE, cornerDotsActivityForTurn(mixed, running = true)?.state)
    }

    @Test
    fun latestRunningToolWins() {
        val messages =
            listOf(
                userMessage(),
                assistantMessage(tool("Read", status = "running")),
                assistantMessage(tool("Grep", status = "running")),
                assistantMessage(tool("Write", status = "running")),
            )
        assertEquals("最后一个在跑的工具决定状态", CornerDotsState.WRITE, cornerDotsActivityForTurn(messages, running = true)?.state)
        // 同一消息内部的顺序同样生效。
        val sameMessage =
            listOf(
                userMessage(),
                assistantMessage(
                    tool("Write", status = "running"),
                    tool("Read", status = "running"),
                ),
            )
        assertEquals(CornerDotsState.READ, cornerDotsActivityForTurn(sameMessage, running = true)?.state)
    }

    @Test
    fun toolsFromPreviousTurnsAreIgnored() {
        val messages =
            listOf(
                userMessage("上一轮"),
                assistantMessage(tool("Bash", status = "running")),
                userMessage("这一轮"),
                assistantMessage(tool("Read", status = "success"), ZPart.Text("回答")),
            )
        assertEquals(
            "最后一个用户消息之前（上一轮）的在跑工具不算当前回合",
            CornerDotsState.THINK,
            cornerDotsActivityForTurn(messages, running = true)?.state,
        )
        // 当前回合里又有在跑的工具时，只看当前回合。
        val currentTurn =
            messages +
                assistantMessage(tool("Grep", status = "running"))
        assertEquals(CornerDotsState.SEARCH, cornerDotsActivityForTurn(currentTurn, running = true)?.state)

        // 没有用户消息时（例如新会话恢复）扫描全部消息。
        val noUser =
            listOf(
                assistantMessage(tool("Write", status = "running")),
            )
        assertEquals(CornerDotsState.WRITE, cornerDotsActivityForTurn(noUser, running = true)?.state)
    }

    @Test
    fun scheduledToolCountsAsRunning() {
        val messages =
            listOf(
                userMessage(),
                assistantMessage(tool("Read", status = "running"), tool("Write", status = "scheduled")),
            )
        assertEquals(CornerDotsState.WRITE, cornerDotsActivityForTurn(messages, running = true)?.state)
        val onlyScheduled =
            listOf(
                userMessage(),
                assistantMessage(tool("Bash", status = "scheduled")),
            )
        assertEquals(CornerDotsState.CODE, cornerDotsActivityForTurn(onlyScheduled, running = true)?.state)
    }

    @Test
    fun snapshotCatchingUpHandsActivityToFooterEvenWhileToolIsRunning() {
        val thought = assistantMessage(ZPart.Reasoning("ab"))
        val action = assistantMessage(tool("Read"))
        val messages = listOf(userMessage(), thought, action)
        val live = mapOf(thought.id to StringBuilder("abcd"))
        fun activity() = cornerDotsActivityForTurn(messages, running = true, liveReasoning = live)

        assertEquals(CornerDotsActivity(CornerDotsState.READ, thought.id), activity())
        thought.parts += ZPart.Reasoning("cd")
        assertEquals(CornerDotsActivity(CornerDotsState.READ, null), activity())
        action.parts[0] = tool("Write", status = "scheduled")
        assertEquals(CornerDotsActivity(CornerDotsState.WRITE, null), activity())
        action.parts[0] = tool("Write", status = "success")
        assertEquals(CornerDotsActivity(CornerDotsState.THINK, null), activity())
        live.getValue(thought.id).append("e")
        assertEquals(CornerDotsActivity(CornerDotsState.THINK, thought.id), activity())
        assertNull(cornerDotsActivityForTurn(messages, running = false, liveReasoning = live))
    }

    @Test
    fun onlyLatestLiveReasoningInCurrentTurnCanOwnDots() {
        val previous = assistantMessage(tool("Bash"))
        val first = assistantMessage(ZPart.Reasoning(""))
        val last = assistantMessage()
        val messages = listOf(previous, userMessage(), first, last)
        val live = mutableMapOf(previous.id to "old", first.id to "", last.id to "")
        fun activity() = cornerDotsActivityForTurn(messages, running = true, liveReasoning = live)

        assertEquals(CornerDotsActivity(CornerDotsState.THINK, null), activity())
        live[first.id] = "first"
        live[last.id] = "last"
        assertEquals(CornerDotsActivity(CornerDotsState.THINK, last.id), activity())
    }

    // ------------------------------------------------------------ 源码守卫

    private fun source(relative: String): String? {
        // 与 SettingsSpacingTest / ComposeUiContractTest 同一套定位：从 user.dir 逐级向上找
        // app/src/main，兼容 Gradle 的模块目录与仓库根目录两种工作目录。
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            listOf(File(dir, relative), File(dir, "app/$relative")).firstOrNull { it.isFile }?.let { return it.readText() }
            dir = dir.parentFile
        }
        return null
    }

    /** 去掉注释，避免说明文字参与匹配。 */
    private fun code(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val next = text.getOrNull(i + 1)
            if (c == '"') {
                // 字符串字面量原样保留（转义字符跳过）。
                out.append(c)
                i++
                while (i < text.length) {
                    out.append(text[i])
                    if (text[i] == '\\' && i + 1 < text.length) {
                        out.append(text[i + 1])
                        i += 2
                        continue
                    }
                    if (text[i] == '"') {
                        i++
                        break
                    }
                    i++
                }
                continue
            }
            val lineComment = c == '/' && next == '/'
            val blockComment = c == '/' && next == '*'
            when {
                lineComment -> {
                    while (i < text.length && text[i] != '\n') i++
                }

                blockComment -> {
                    val end = text.indexOf("*/", i + 2)
                    i = if (end < 0) text.length else end + 2
                }

                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    @Test
    fun mainChatPageUsesCornerDotsInsteadOfLatticeLoader() {
        val page = source("src/main/java/com/coda/mobileui/ui/MainChatPage.kt")
        assertTrue("找不到 ui/MainChatPage.kt", page != null)
        val body = code(page!!)
        assertTrue("MainChatPage 应使用 CornerDots 绘制加载指示器", body.contains("CornerDots("))
        assertFalse("MainChatPage 不应再引用旧 LatticeLoader", body.contains("LatticeLoader"))
        // 思考块与「正在生成…」两处都换成 CornerDots（原 LatticeLoader 的两处调用点）。
        assertEquals(
            "思考块与「正在生成…」行各应有一处 CornerDots 调用",
            2,
            Regex("""(?<![A-Za-z])CornerDots\(""").findAll(body).count(),
        )
        // 在已有聊天列表快照上只推导一次，不在每条历史消息里重新拷贝 / 遍历。
        assertEquals(1, Regex("""(?<!fun )cornerDotsActivityForTurn\(""").findAll(body).count())
        assertEquals(1, Regex("""host\.zc\.messages\.toList\(\)""").findAll(body).count())
        assertFalse(body.contains("turnHasReasoning("))
    }

    @Test
    fun codaWidgetsNoLongerDefinesLatticeLoader() {
        val widgets = source("src/main/java/com/coda/mobileui/ui/CodaWidgets.kt")
        assertTrue("找不到 ui/CodaWidgets.kt", widgets != null)
        val body = code(widgets!!)
        assertFalse("CodaWidgets 不应再定义 fun LatticeLoader(", body.contains("fun LatticeLoader("))
        assertFalse("CodaWidgets 不应再保留 LatticeTiming", body.contains("LatticeTiming"))
        assertFalse("CodaWidgets 不应再保留 latticePulse 等旧脉冲函数", body.contains("latticePulse"))
        assertTrue("StatusMark 仍应保留在 CodaWidgets 里", body.contains("fun StatusMark("))
        assertTrue("defaultSize 仍应保留在 CodaWidgets 里", body.contains("fun Modifier.defaultSize("))
    }

    @Test
    fun cornerDotsModelAndCanvasArePresent() {
        val canvas = source("src/main/java/com/coda/mobileui/ui/CornerDotsCanvas.kt")
        assertTrue("找不到 ui/CornerDotsCanvas.kt", canvas != null)
        val canvasCode = code(canvas!!)
        assertTrue("CornerDotsCanvas.kt 应定义 fun CornerDots(", canvasCode.contains("fun CornerDots("))
        val model = source("src/main/java/com/coda/mobileui/ui/CornerDots.kt")
        assertTrue("找不到 ui/CornerDots.kt", model != null)
        assertTrue("CornerDots.kt 应定义 cornerDotsStateForTool", code(model!!).contains("fun cornerDotsStateForTool("))
    }
}
