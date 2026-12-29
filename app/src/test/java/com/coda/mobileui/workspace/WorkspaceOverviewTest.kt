package com.coda.mobileui.workspace

import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w393dp-h873dp-440dpi")
class WorkspaceOverviewTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    // 只用内存里的只读标签，不启动工作区的恢复、写盘和内核。
    private fun showOverview(count: Int): WorkspaceActivity {
        val host = Robolectric.buildActivity(WorkspaceActivity::class.java).get()
        ReflectionHelpers.setField(host, "root", compose.activity.cacheDir)
        ReflectionHelpers.setField(host, "restorePending", true)
        repeat(count) {
            host.openReadOnlyEditor("tab-$it", "body")
            host.promotePage(checkNotNull(host.activePage()))
        }
        compose.setContent { host.WorkspaceScreen(rememberLayerBackdrop()) }
        compose.onNodeWithText(count.toString()).performTouchInput { click() }
        compose.onNodeWithContentDescription("关闭标签总览").assertIsDisplayed()
        return host
    }

    // 在下层按钮的坐标注入触摸，不能用绕过命中测试的语义 performClick。
    @Test
    fun overviewBlocksEditorCloseButCardsRemainInteractive() {
        val host = showOverview(3)
        compose.onNodeWithContentDescription("关闭编辑器").performTouchInput { click() }
        compose.onNodeWithContentDescription("关闭标签总览").assertIsDisplayed()
        assertEquals("tab-2", host.activePage()?.title)

        compose.onAllNodesWithContentDescription("关闭标签")[0].performTouchInput { click() }
        compose.onNodeWithText("tab-0").assertDoesNotExist()
        // 轻点时手指略微移动也应选中卡片；父层不能抢走所有 MOVE 事件。
        compose.onNodeWithText("tab-1").performTouchInput {
            down(center)
            moveBy(Offset(1f, 0f))
            up()
        }
        compose.onNodeWithContentDescription("关闭标签总览").assertDoesNotExist()
        assertEquals("tab-1", host.activePage()?.title)
    }

    @Test
    fun overviewBlocksToolbarBackAndCloseRestoresPageInput() {
        val host = showOverview(3)
        compose.onNodeWithContentDescription("返回").assertIsEnabled().performTouchInput { click() }
        compose.onNodeWithContentDescription("关闭标签总览").assertIsDisplayed()
        compose.onNodeWithContentDescription("关闭标签总览").performTouchInput { click() }
        compose.onNodeWithContentDescription("关闭标签总览").assertDoesNotExist()
        compose.onNodeWithContentDescription("关闭编辑器").performTouchInput { click() }
        compose.runOnIdle { assertEquals("tab-1", host.activePage()?.title) }
    }

    @Test
    fun tappingCardGapDoesNotDismissAndSwipingItScrolls() {
        showOverview(16)
        val grid = compose.onNode(hasScrollAction() and hasAnyDescendant(hasContentDescription("关闭标签")))
        grid.performTouchInput { click(center) }
        compose.onNodeWithText("tab-0").assertIsDisplayed()
        grid.performTouchInput { swipeUp() }
        compose.onNodeWithText("tab-0").assertIsNotDisplayed()
        compose.onNodeWithContentDescription("关闭标签总览").assertIsDisplayed()
    }
}
