package com.coda.mobileui.workspace

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import java.io.IOException
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w393dp-h873dp-440dpi")
class TerminalUiTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private lateinit var host: WorkspaceActivity
    private lateinit var page: TerminalPage
    private val clipboard get() = checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java))

    @Before
    fun showTerminal() {
        host = Robolectric.buildActivity(WorkspaceActivity::class.java).get()
        ReflectionHelpers.setField(host, "root", compose.activity.cacheDir)
        page = TerminalPage(host, JSONObject())
        compose.setContent { page.TerminalContent() }
    }

    @After
    fun closeTerminal() {
        page.onClosed()
    }

    /** 跳过真实环境准备；用内存 shell 走页面的 attach、读写和主线程回显。 */
    private fun connect(onFlush: () -> Unit = {}): TerminalSessionTest.Shell {
        var prime = true
        val shell = TerminalSessionTest.Shell(onFlush = { if (prime) prime = false else onFlush() })
        compose.runOnIdle {
            val lifecycle = ReflectionHelpers.getField<TerminalLifecycle>(page, "lifecycle")
            val owner = checkNotNull(lifecycle.open())
            owner.start { shell }
            val type = TerminalPage::class.java
            MethodHandles
                .privateLookupIn(type, MethodHandles.lookup())
                .findVirtual(type, "attach", MethodType.methodType(Void.TYPE, TerminalSession::class.java))
                .invokeWithArguments(page, owner)
        }
        compose.waitUntil(5_000) { shell.flushes.get() == 1 }
        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        compose.onNodeWithText("运行中").assertIsDisplayed()
        shell.getOutputStream().reset()
        return shell
    }

    private fun awaitText(text: String) {
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()
    }

    @Test
    fun toolbarIdentifiesEachTabAndOffersRestartAfterExit() {
        compose.onNodeWithText("正在启动会话").assertIsDisplayed()
        compose.onNodeWithContentDescription("粘贴").assertIsNotEnabled()
        val shell = connect()
        val label = page.subtitle().substringBefore(" · ")
        compose.onNodeWithText(label).assertIsDisplayed()
        val other = TerminalPage(host, JSONObject())
        assertNotEquals(label, other.subtitle().substringBefore(" · "))
        other.onClosed()
        shell.destroyForcibly()
        awaitText("会话已结束")
        compose.runOnIdle { page.onMenuItem("刷新") }
        compose.onNodeWithContentDescription("重开会话").assertIsEnabled()
        compose.onNodeWithContentDescription("粘贴").assertDoesNotExist()
        assertTrue(page.subtitle().startsWith("$label · 会话已结束"))
    }

    @Test
    fun refreshKeepsLiveShellAndOnlyExplicitRestartAsksForConfirmation() {
        val shell = connect()
        compose.onNode(hasSetTextAction()).performTextInput("未完成😀")
        awaitText("未完成😀")
        compose.runOnIdle { page.onMenuItem("刷新") }
        assertTrue(shell.isAlive)
        compose.onNodeWithText("未完成😀", substring = true).assertIsDisplayed()
        compose.onNodeWithText("确认重开会话？").assertDoesNotExist()
        compose.runOnIdle { page.onMenuItem("重开会话") }
        compose.onNodeWithText("确认重开会话？").assertIsDisplayed()
        assertTrue(shell.isAlive)
        compose.onNodeWithText("取消").performClick()
        assertTrue(shell.isAlive)
        compose.onNodeWithText("未完成😀", substring = true).assertIsDisplayed()
        assertEquals(2, shell.flushes.get())

        // 停在 ensureEnv，不启动真实 shell。只有按下确认才释放旧进程并重置输入。
        compose.runOnIdle {
            ReflectionHelpers.setField(host, "envState", 1)
            page.onMenuItem("重开会话")
        }
        compose.onNodeWithText("重开会话").performClick()
        assertFalse(shell.isAlive)
        compose.onNodeWithText("未完成😀", substring = true).assertDoesNotExist()
        compose.onNodeWithText("正在启动会话").assertIsDisplayed()
        compose.runOnIdle { page.onMenuItem("刷新") }
        assertEquals(1, ReflectionHelpers.getField<List<*>>(host, "envWaiters").size)
    }

    @Test
    fun modifierIsAnnouncedAndConsumedByOneKeyOnly() {
        val shell = connect()
        val ctrl = compose.onNodeWithText("CTRL")
        ctrl.assertIsOff().performClick().assertIsOn()
        compose.onNode(hasSetTextAction()).performTextInput("c")
        ctrl.assertIsOff()
        compose.onNodeWithText("/").performClick()
        compose.waitUntil(5_000) { shell.flushes.get() == 3 }
        assertEquals("\u0003/", shell.getOutputStream().toString("UTF-8"))
    }

    @Test
    fun pasteWaitsForFlushAndCopyOmitsCursorAndFeedback() {
        val release = CountDownLatch(1)
        val command = "echo 你好 😀"
        val shell = connect { check(release.await(10, TimeUnit.SECONDS)) }
        try {
            clipboard.setPrimaryClip(ClipData.newPlainText("test", command))
            compose.onNodeWithContentDescription("粘贴").performClick()
            compose.onNodeWithText("正在粘贴").assertIsDisplayed()
            compose.onNodeWithText(command, substring = true).assertDoesNotExist()
        } finally {
            release.countDown()
        }
        awaitText("已粘贴")
        assertEquals(command, shell.getOutputStream().toString("UTF-8"))
        compose.onNodeWithContentDescription("复制全部输出").performClick()
        compose.onNodeWithText("已复制输出").assertIsDisplayed()
        val clip = checkNotNull(clipboard.primaryClip)
        assertEquals("会话已启动：${host.root.absolutePath}\n› $command", clip.getItemAt(0).text.toString())
        assertTrue(checkNotNull(clip.description.extras).getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
        compose.onNodeWithContentDescription("清屏").performClick()
        compose.onNodeWithText("已清屏").assertIsDisplayed()
        compose.onNodeWithText(command, substring = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("复制全部输出").performClick()
        assertEquals(
            "› $command",
            clipboard.primaryClip
                ?.getItemAt(0)
                ?.text
                .toString(),
        )
        assertEquals(2, shell.flushes.get())
    }

    @Test
    fun emptyOrOversizedClipboardShowsFeedbackWithoutSendingAnything() {
        val shell = connect()
        val paste = compose.onNodeWithContentDescription("粘贴")
        clipboard.setPrimaryClip(ClipData.newPlainText("test", ""))
        paste.performClick()
        compose.onNodeWithText("剪贴板无文本").assertIsDisplayed()
        // 字符数未超限，UTF-8 编码后才超出会话的字节预算。
        clipboard.setPrimaryClip(ClipData.newPlainText("test", "中".repeat(TerminalSession.MAX_INPUT_BYTES / 3 + 1)))
        paste.performClick()
        compose.onNodeWithText("粘贴内容过长").assertIsDisplayed()
        assertEquals(1, shell.flushes.get())
    }

    @Test
    fun clearDuringPasteKeepsTheEditLineButDiscardsLateSuccessFeedback() {
        val release = CountDownLatch(1)
        connect { check(release.await(10, TimeUnit.SECONDS)) }
        try {
            clipboard.setPrimaryClip(ClipData.newPlainText("test", "late paste"))
            compose.onNodeWithContentDescription("粘贴").performClick()
            compose.onNodeWithText("正在粘贴").assertIsDisplayed()
            compose.onNodeWithContentDescription("清屏").performClick()
        } finally {
            release.countDown()
        }
        // 下一次输入回显时，前一次粘贴的写入回调必然已经处理完。
        compose.onNode(hasSetTextAction()).performTextInput("fresh input")
        awaitText("fresh input")
        compose.onNodeWithText("› late pastefresh input", substring = true).assertIsDisplayed()
        compose.onNodeWithText("已粘贴").assertDoesNotExist()
        compose.onNodeWithText("已清屏").assertIsDisplayed()
    }

    @Test
    fun failedPasteShowsRecoveryInsteadOfSuccessOrUnconfirmedEcho() {
        connect { throw IOException("failed") }
        clipboard.setPrimaryClip(ClipData.newPlainText("test", "not delivered"))
        compose.onNodeWithContentDescription("粘贴").performClick()
        awaitText("写入失败")
        compose.onNodeWithContentDescription("重开会话").assertIsDisplayed()
        compose.onNodeWithText("已粘贴").assertDoesNotExist()
        compose.onNodeWithText("not delivered", substring = true).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "w560dp-h200dp-mdpi")
    fun shortViewportKeepsTranscriptAndKeyboardActionsReachable() {
        connect()
        compose.onNodeWithText("会话已启动", substring = true).assertIsDisplayed()
        compose.onNodeWithText("PGDN").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("清屏").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun multilinePasteRequiresConfirmationAndUsesTheReviewedClipboardSnapshot() {
        val shell = connect()
        val commands = "echo one\necho two\n"
        clipboard.setPrimaryClip(ClipData.newPlainText("test", commands))
        val paste = compose.onNodeWithContentDescription("粘贴")
        paste.performClick()
        compose.onNodeWithText("取消").performClick()
        assertEquals(1, shell.flushes.get())
        paste.performClick()
        compose.onNodeWithText("确认粘贴到终端？").assertIsDisplayed()
        clipboard.setPrimaryClip(ClipData.newPlainText("test", "other"))
        compose.onNodeWithText("继续粘贴").performClick()
        awaitText("已粘贴")
        assertEquals(commands, shell.getOutputStream().toString("UTF-8"))
        assertEquals(2, shell.flushes.get())
    }

    @Test
    fun growingTranscriptFollowsUnlessReadingHistoryAndClearRestoresFollow() {
        connect()
        val input = compose.onNode(hasSetTextAction())
        val output = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))

        fun range() = output.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]

        fun append(tag: String) {
            input.performTextInput("line\n".repeat(80) + "$tag\n")
            awaitText(tag)
        }

        fun scrollBack() {
            output.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, -500f) }
            compose.onNodeWithText("回到底部").assertIsDisplayed()
        }

        append("initial")
        assertTrue(range().maxValue() > 500f)
        assertEquals(range().maxValue(), range().value(), 1f)
        scrollBack()
        val position = range().value()
        append("whileReading")
        assertEquals(position, range().value(), 1f)
        compose.onNodeWithText("回到底部").performClick()
        append("afterJump")
        assertEquals(range().maxValue(), range().value(), 1f)
        scrollBack()
        compose.onNodeWithContentDescription("清屏").performClick()
        compose.onNodeWithText("回到底部").assertDoesNotExist()
        append("afterClear")
        assertEquals(range().maxValue(), range().value(), 1f)
    }
}
