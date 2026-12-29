package com.coda.mobileui.workspace

import android.view.KeyEvent
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.coda.mobileui.bottomSafeInsetPx
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w393dp-h873dp-440dpi")
class WorkspaceInsetsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private lateinit var view: View

    // 跳过 onCreate：只测布局与输入，不启动工作区恢复、终端会话或内核。
    private fun host(): WorkspaceActivity =
        Robolectric.buildActivity(WorkspaceActivity::class.java).get().also {
            ReflectionHelpers.setField(it, "root", compose.activity.cacheDir)
        }

    private fun show(page: @Composable () -> Unit) {
        compose.setContent {
            view = LocalView.current
            WorkspaceLayout(
                barBackground = Color.Black,
                barDivider = Color.Gray,
                page = { Box(Modifier.fillMaxSize().testTag("page")) { page() } },
                tools = { Box(Modifier.fillMaxSize().testTag("tools")) },
            )
        }
    }

    private fun insets(
        nav: Int,
        ime: Int,
        visible: Boolean,
    ) {
        val insets =
            WindowInsetsCompat
                .Builder()
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, nav))
                .setVisible(WindowInsetsCompat.Type.navigationBars(), nav > 0)
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, ime))
                .setVisible(WindowInsetsCompat.Type.ime(), visible)
                .build()
        compose.runOnIdle { ViewCompat.dispatchApplyWindowInsets(view, insets) }
        compose.waitForIdle()
    }

    private fun checkLayout(bottom: Int): Float {
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val tools = compose.onNodeWithTag("tools").fetchSemanticsNode().boundsInRoot
        val page = compose.onNodeWithTag("page").fetchSemanticsNode().boundsInRoot
        assertEquals(root.bottom - bottom, tools.bottom, 0f)
        assertEquals(with(compose.density) { 52.dp.roundToPx().toFloat() }, tools.height, 0f)
        assertEquals(tools.top - with(compose.density) { 1.dp.roundToPx() }, page.bottom, 0f)
        return page.bottom
    }

    @Test
    fun terminalKeysStayAboveToolsThroughImeShowAndHide() {
        val terminal = TerminalPage(host(), JSONObject())
        show { terminal.TerminalContent() }

        fun keyBottom() =
            compose
                .onNodeWithText("CTRL")
                .fetchSemanticsNode()
                .boundsInRoot.bottom
        insets(nav = 65, ime = 0, visible = false)
        val gap = checkLayout(65) - keyBottom()
        assertTrue(gap >= 0f && gap < with(compose.density) { 34.dp.toPx() })
        insets(nav = 65, ime = 500, visible = true)
        assertEquals(gap, checkLayout(500) - keyBottom(), 0f)
        // 部分设备隐藏后仍上报上一次高度，不能一直悬空。
        insets(nav = 65, ime = 500, visible = false)
        assertEquals(gap, checkLayout(65) - keyBottom(), 0f)
        insets(nav = 80, ime = 30, visible = true)
        checkLayout(80)
    }

    @Test
    fun missingNavigationInsetFallsBackAndIgnoresHiddenImeHeight() {
        show {}
        insets(nav = 0, ime = 0, visible = false)
        checkLayout(compose.activity.bottomSafeInsetPx())
        insets(nav = 0, ime = 500, visible = false)
        checkLayout(compose.activity.bottomSafeInsetPx())
    }

    @Test
    fun editorLastLineCanScrollAboveTheBarWithImeVisible() {
        val host = host()
        ReflectionHelpers.setField(host, "restorePending", true)
        val file = File.createTempFile("insets", ".txt", host.cacheDir)
        host.openEditor(
            file.absolutePath,
            prefetched = EditorContent("", Charsets.UTF_8, false, EditorSavePolicy.version(file.readBytes())),
        )
        val editor = host.activePage() as EditorPage
        show { editor.FilesContent() }
        insets(nav = 65, ime = 500, visible = true)
        val field = compose.onNode(hasSetTextAction())
        field.performTextInput("text\n".repeat(100) + "last line")
        val height = field.fetchSemanticsNode().size.height
        val scroll = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
        scroll.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, height.toFloat()) }
        val bottom = checkLayout(500)
        val node = field.fetchSemanticsNode()
        assertTrue(node.size.height > bottom)
        assertEquals(node.positionInRoot.y + node.size.height, node.boundsInRoot.bottom, 1f)
        assertTrue(node.boundsInRoot.bottom in 1f..bottom)
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun terminalHardwareKeyPolicyKeepsBackUnhandledAndPairsHandledActions() {
        val terminal = TerminalPage(host(), JSONObject())
        val shell = TerminalSessionTest.Shell()
        val lifecycle = ReflectionHelpers.getField<TerminalLifecycle>(terminal, "lifecycle")
        val session = checkNotNull(lifecycle.open())
        session.start { shell }
        ReflectionHelpers.setField(terminal, "attached", session)
        val passed = mutableListOf<Pair<Int, Int>>()
        compose.setContent {
            Box(
                Modifier.onKeyEvent {
                    passed += it.nativeKeyEvent.keyCode to it.nativeKeyEvent.action
                    true
                },
            ) { terminal.TerminalContent() }
        }
        val input = compose.onNode(hasSetTextAction())
        input.performSemanticsAction(SemanticsActions.RequestFocus)
        input.performKeyInput {
            for (key in listOf(Key.A, Key.Backspace, Key.Enter, Key.NumPadEnter, Key.Back)) {
                keyDown(key)
                keyUp(key)
            }
        }
        assertEquals(
            listOf(KeyEvent.KEYCODE_BACK to KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK to KeyEvent.ACTION_UP),
            passed,
        )
        assertEquals("a\u007f\n\n", shell.getOutputStream().toString("UTF-8"))
        terminal.onClosed()
        shell.assertReleased()
    }
}
