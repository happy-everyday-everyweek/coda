package com.coda.mobileui.ui

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.coda.mobileui.ComposerDraft
import com.coda.mobileui.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

/** 走会话页的真实手势、布局与发送回调，不复制条目高度、偏移或选档公式。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-rCN-w393dp-h873dp-notnight-440dpi")
class MainSendGestureTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val state = MainUiState()
    private val sent = mutableListOf<String>()
    private var defaultIndex = 1
    private lateinit var sendDescription: String

    @Before
    fun setUp() {
        sendDescription = compose.activity.getString(R.string.send)
        state.input = "draft"
        compose.setContent {
            CodaTheme {
                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(top = 37.dp, end = 16.dp, bottom = 20.dp)
                        .onGloballyPositioned { state.rootOriginWindow = it.positionInWindow() },
                ) {
                    Box(Modifier.align(Alignment.BottomEnd)) {
                        MainSendButton(state, { defaultIndex }) { sent += it.mode }
                    }
                    MainSendModeStrip(state)
                }
            }
        }
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun keyboardScreenReaderAndModesUseTheSameEnabledAction() {
        val button = compose.onNodeWithContentDescription(sendDescription)
        button.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)).assertHasClickAction()
        button.performClick()
        button.performSemanticsAction(SemanticsActions.RequestFocus)
        button.performKeyInput { pressKey(Key.Enter) }
        button.performKeyInput { pressKey(Key.Spacebar) }
        val actions = button.fetchSemanticsNode().config[SemanticsActions.CustomActions]
        compose.runOnIdle {
            for (mode in listOf("Yolo", "Build", "Chat")) {
                assertTrue(actions.single { it.label.contains(mode) }.action())
            }
        }
        compose.runOnIdle {
            assertEquals(listOf("Build", "Build", "Build", "Yolo", "Build", "Chat"), sent)
            state.input = ""
        }
        button.assertIsNotEnabled()
        button.performTouchInput {
            down(center)
            up()
        }
        compose.runOnIdle { state.composerDraft.awaitingPicker = true }
        compose.onNodeWithContentDescription("正在导入附件").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(6, sent.size) }
    }

    @Test
    fun downFreezesModeAndDraftEvenWhenTextIsRestoredBeforeRelease() {
        val button = compose.onNodeWithContentDescription(sendDescription)
        button.performTouchInput { down(center) }
        defaultIndex = 0
        button.performTouchInput { up() }
        button.performTouchInput { down(center) }
        compose.runOnIdle {
            state.input = "edited"
            state.input = "draft"
        }
        button.performTouchInput { up() }
        compose.runOnIdle { assertEquals(listOf("Build"), sent) }
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun staleKeyboardAndAccessibilityIntentsCannotSendAnEditedOrReadOnlyDraft() {
        val button = compose.onNodeWithContentDescription(sendDescription)
        val modes = button.fetchSemanticsNode().config[SemanticsActions.CustomActions]
        button.performSemanticsAction(SemanticsActions.RequestFocus)
        button.performKeyInput { keyDown(Key.Enter) }
        compose.runOnIdle { state.input = "different" }
        button.performKeyInput { keyUp(Key.Enter) }
        compose.runOnIdle {
            assertFalse(modes.first().action())
            state.sendRuntime = SendRuntime(null, readOnly = true, running = true)
        }
        button.assertIsNotEnabled()
        compose.runOnIdle {
            assertTrue(sent.isEmpty())
            assertFalse(state.sendMode.visible)
        }
    }

    private fun button() = compose.onNodeWithContentDescription(sendDescription).fetchSemanticsNode().boundsInRoot.center

    private fun longPress(): Offset {
        val buttonCenter = button()
        compose.onNodeWithContentDescription(sendDescription).performTouchInput { down(center) }
        // 先让按下触发的重组启动 LaunchedEffect，再推进长按和布局所需的两个时钟。
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(650)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(650))
        compose.waitForIdle()
        assertTrue("down=$buttonCenter window=${state.sendButtonCenterWindow} sent=$sent", state.sendMode.visible)
        return buttonCenter
    }

    // 标签与圆点在同一行垂直居中，点列与发送按钮对齐。
    private fun dot(label: String) = Offset(button().x, compose.onNodeWithText(label).fetchSemanticsNode().boundsInRoot.center.y)

    @Test
    fun replacingDraftWhileChoosingModeCancelsTheGestureEvenForTheSameSession() {
        compose.runOnIdle {
            state.sendRuntime = SendRuntime("A", readOnly = false, running = false)
            state.composerDraft = ComposerDraft("A").apply { text = "draft" }
        }
        longPress()
        val chat = dot("Chat")
        compose.onRoot().performTouchInput { moveTo(chat) }
        compose.runOnIdle { state.composerDraft = ComposerDraft("A") }
        compose.onRoot().performTouchInput { up() }
        compose.runOnIdle {
            assertTrue(sent.isEmpty())
            assertFalse(state.sendMode.visible)
            assertFalse(state.sendCancelling)
        }
    }

    @Test
    fun sendLabelMatchesEachDisplayedRowFromEveryDefault() {
        val labels = listOf("Yolo", "Build", "Chat")
        for (default in labels.indices) {
            defaultIndex = default
            for ((index, label) in labels.withIndex()) {
                longPress()
                val point = dot(label)
                compose.onRoot().performTouchInput { moveTo(point) }
                compose.runOnIdle {
                    assertEquals(index, state.sendMode.selectedIndex)
                    assertFalse(state.sendCancelling)
                }
                compose.onRoot().performTouchInput { up() }
                compose.runOnIdle {
                    assertEquals("${labels[default]} → $label", listOf(label), sent)
                    assertFalse(state.sendMode.visible)
                    sent.clear()
                }
            }
        }
    }

    @Test
    fun releasingOnChatDoesNotSendPreviouslyHighlightedYolo() {
        longPress()
        val yolo = dot("Yolo")
        val chat = dot("Chat")
        compose.onRoot().performTouchInput { moveTo(yolo) }
        compose.runOnIdle { assertEquals(0, state.sendMode.selectedIndex) }
        compose.onRoot().performTouchInput {
            updatePointerTo(0, chat)
            up()
        }
        compose.runOnIdle { assertEquals(listOf("Chat"), sent) }
    }

    @Test
    fun onlyTapUsesDefaultAndReturningToButtonOrCancellingNeverSends() {
        defaultIndex = 0
        val buttonCenter = longPress()
        val yolo = dot("Yolo")
        compose.onRoot().performTouchInput {
            moveTo(yolo)
            moveTo(buttonCenter)
            up()
        }
        longPress()
        compose.onRoot().performTouchInput { up() }
        longPress()
        compose.onRoot().performTouchInput {
            moveTo(yolo)
            cancel()
        }
        compose.runOnIdle {
            assertTrue(sent.isEmpty())
            assertFalse(state.sendMode.visible)
            assertFalse(state.sendCancelling)
        }
        compose.onRoot().performTouchInput {
            down(buttonCenter)
            up()
        }
        compose.runOnIdle { assertEquals(listOf("Yolo"), sent) }
    }
}
