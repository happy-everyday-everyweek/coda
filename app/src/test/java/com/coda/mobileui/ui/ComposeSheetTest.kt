package com.coda.mobileui.ui

import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.coda.mobileui.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

/**
 * ComposeCodaSheet 的冒烟与交互语义测试（#1136）。
 *
 * 覆盖：Builder 链与 isShowing 生命周期、onDismiss 叠加与派发（含异常保护）、点遮罩关闭、
 * navigate 换页不关闭、refreshContent 更新内容与页脚、紧凑模式、头部操作行，以及停靠/
 * 关闭阈值等纯函数口径（与旧 CodaSheet 保持一致）。
 *
 * 同步方式：由 ComposeTestRule 的 `waitForIdle()` 驱动组合与布局，再按需手动测量
 * decorView；文本从浮层 ComposeView 的语义树（SemanticsOwner）读取，不依赖内部视图树。
 *
 * 浮层本身不直接链接 backdrop：只有 BaseActivity 实现 SheetScrimHost 才加载模糊库，
 * 因此这些交互用例在 CI 的 JDK 17 上也会真实执行，不再按 Java 版本跳过。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-rCN-w393dp-h873dp-notnight-440dpi")
class ComposeSheetTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private fun launch(): ComponentActivity {
        composeRule.setContent {
            CodaTheme {
                Surface(
                    color = MaterialTheme.colorScheme.background,
                    modifier = Modifier.fillMaxSize(),
                ) {}
            }
        }
        return composeRule.activity
    }

    private fun settle() {
        composeRule.waitForIdle()
    }

    /**
     * Robolectric 默认不跑真实布局，decorView 尺寸可能还是 0：按屏幕像素手动
     * measure/layout 一次（与 ComposeSmokeTest 同法），浮层与语义树才拿得到尺寸。
     */
    private fun layout(activity: ComponentActivity) {
        settle()
        val root = activity.window.decorView
        val dm = activity.resources.displayMetrics
        root.measure(
            View.MeasureSpec.makeMeasureSpec(dm.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, dm.widthPixels, dm.heightPixels)
        settle()
    }

    private fun waitForDismiss() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
        settle()
    }

    /** 浮层 ComposeView：decorView 最后一个 ComposeView 子 View（show 时追加到顶端）。 */
    private fun overlayView(activity: ComponentActivity): View? {
        val decor = activity.window.decorView as ViewGroup
        var last: View? = null
        for (i in 0 until decor.childCount) {
            val child = decor.getChildAt(i)
            if (child.javaClass.name.contains("ComposeView")) last = child
        }
        return last
    }

    /** 浮层语义文本：读浮层 ComposeView 下 AndroidComposeView 的 SemanticsOwner。 */
    private fun overlayTexts(activity: ComponentActivity): List<String> {
        val overlay = overlayView(activity) ?: return emptyList()
        val compose = findAndroidComposeView(overlay) ?: return emptyList()
        val owner = compose.semanticsOwner
        val out = mutableListOf<String>()

        fun walk(n: SemanticsNode) {
            n.config.getOrNull(SemanticsProperties.Text)?.forEach { out += it.text }
            n.children.forEach { walk(it) }
        }
        walk(owner.rootSemanticsNode)
        return out
    }

    private fun findAndroidComposeView(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findAndroidComposeView(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    /** 在浮层上点一个点：派发 ACTION_DOWN + ACTION_UP（浮层根是全屏遮罩）。 */
    private fun tapOverlay(
        activity: ComponentActivity,
        x: Float,
        y: Float,
    ) {
        val overlay = overlayView(activity) ?: error("浮层不存在")
        val down = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(0L, 10L, MotionEvent.ACTION_UP, x, y, 0)
        overlay.dispatchTouchEvent(down)
        settle()
        overlay.dispatchTouchEvent(up)
        settle()
        down.recycle()
        up.recycle()
    }

    @Test
    fun showAndDismissFiresCallbacksAndRemovesOverlay() {
        val activity = launch()
        val sheet = ComposeCodaSheet(activity)
        var fired = 0
        sheet
            .title("标题")
            .subtitle("副标题")
            .content { Column { Text("正文") } }
            .primaryAction("确定") { it.dismiss() }
            .secondaryAction("取消") { it.dismiss() }
            .onDismiss { fired++ }
        assertFalse(sheet.isShowing)
        sheet.show()
        assertTrue(sheet.isShowing)
        assertNotNull("show 后应在 decorView 顶端加一层 ComposeView", overlayView(activity))
        settle()
        layout(activity)
        val texts = overlayTexts(activity)
        assertTrue("副标题应渲染：$texts", texts.contains("副标题"))
        assertTrue("主按钮应渲染：$texts", texts.contains("确定"))
        assertTrue("副按钮应渲染：$texts", texts.contains("取消"))
        assertTrue("正文应渲染：$texts", texts.contains("正文"))
        sheet.dismiss()
        assertFalse(sheet.isShowing)
        waitForDismiss()
        assertEquals("退出收尾后派发 onDismiss", 1, fired)
        assertTrue("dismiss 后浮层应从 decorView 移除", overlayView(activity) == null)
    }

    @Test
    fun dismissalWaitsForTheActualSpringNotWallClockTime() {
        val activity = launch()
        var dismissed = 0
        val sheet = ComposeCodaSheet(activity).title("面板").onDismiss { dismissed++ }
        sheet.show()
        layout(activity)
        composeRule.mainClock.autoAdvance = false
        try {
            sheet.dismiss()
            composeRule.mainClock.advanceTimeBy(64)
            // 只推进主线程定时器，不推进 Compose 帧；固定 postDelayed 会提前销毁浮层。
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
            assertEquals(0, dismissed)
            assertNotNull(overlayView(activity))
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        // 交还帧时钟后由 Compose 驱动到真正空闲，不假定 spring 的毫秒数。
        settle()
        assertEquals(1, dismissed)
        assertTrue(overlayView(activity) == null)
    }

    @Test
    fun rejectsLateResultsBeforeDismissCallbackAndWhenHostFinishes() {
        val activity = launch()
        val sheet = ComposeCodaSheet(activity)
        var dismissed = false
        sheet.title("正在下载更新").onDismiss { dismissed = true }.show()
        assertTrue(sheet.canReceiveResults)
        sheet.dismiss()
        assertFalse("退出动画尚未结束", dismissed)
        assertFalse("关闭后排队中的下载结果不能拉起安装器", sheet.canReceiveResults)
        waitForDismiss()
        assertTrue(dismissed)

        sheet.show()
        assertTrue(sheet.canReceiveResults)
        activity.finish()
        assertFalse("页面正在退出时不能再接收结果", sheet.canReceiveResults)
    }

    @Test
    fun onDismissStacksInOrderAndGuardsExceptions() {
        val activity = launch()
        val sheet = ComposeCodaSheet(activity)
        val order = mutableListOf<String>()
        sheet
            .onDismiss { order += "a" }
            .onDismiss { throw IllegalStateException("boom") }
            .onDismiss { order += "c" }
        sheet.show()
        sheet.dismiss()
        waitForDismiss()
        assertEquals("按注册顺序执行，单个异常不影响后续", listOf("a", "c"), order)
    }

    @Test
    fun showingTwiceDoesNotStackOverlays() {
        val activity = launch()
        val sheet = ComposeCodaSheet(activity)
        sheet.title("t").show()
        settle()
        layout(activity)
        val first = overlayView(activity)
        sheet.show()
        settle()
        assertTrue(sheet.isShowing)
        assertTrue("重复 show 不得叠加第二个浮层", overlayView(activity) === first)
        sheet.dismiss()
    }

    @Test
    fun tapScrimDismisses() {
        val activity = launch()
        val sheet = ComposeCodaSheet(activity)
        var fired = 0
        sheet.title("t").onDismiss { fired++ }
        sheet.show()
        settle()
        layout(activity)
        val overlay = overlayView(activity)!!
        assertTrue("浮层应有布局尺寸", overlay.width > 0 && overlay.height > 0)
        // 点浮层最上方（面板只占底部 61%，上方是遮罩区域）。
        tapOverlay(activity, overlay.width / 2f, 40f)
        println("SHEET_TEST tapScrim overlay=${overlay.width}x${overlay.height} showing=${sheet.isShowing} fired=$fired")
        assertFalse("点遮罩后 isShowing 应为 false", sheet.isShowing)
        waitForDismiss()
        assertEquals(1, fired)
        assertTrue(overlayView(activity) == null)
    }

    @Test
    fun navigateSwapsPageContentInPlace() {
        val activity = launch()
        val sheet = ComposeCodaSheet(activity)
        sheet
            .title("第一页")
            .content { Column { Text("第一页正文") } }
            .primaryAction("下一步") { it.dismiss() }
        sheet.show()
        settle()
        layout(activity)
        val before = overlayView(activity)
        assertTrue(overlayTexts(activity).contains("第一页"))
        sheet.navigate {
            title("第二页")
            content { Column { Text("第二页正文") } }
            secondaryAction("关闭") { it.dismiss() }
        }
        settle()
        assertTrue("navigate 不关闭卡片", sheet.isShowing)
        assertTrue("同一张卡片换页（浮层不重建）", overlayView(activity) === before)
        val texts = overlayTexts(activity)
        assertTrue("新页标题出现：$texts", texts.contains("第二页"))
        assertTrue("新页正文出现：$texts", texts.contains("第二页正文"))
        assertTrue("旧页主按钮消失：$texts", !texts.contains("下一步"))
        assertTrue("新页副按钮出现：$texts", texts.contains("关闭"))
    }

    @Test
    fun navigateWithEmptyPageKeepsPreviousPage() {
        val activity = launch()
        val sheet = ComposeCodaSheet(activity)
        sheet.title("原页").content { Column { Text("原页正文") } }
        sheet.show()
        settle()
        layout(activity)
        sheet.navigate { /* 什么都没定义 */ }
        settle()
        assertTrue(sheet.isShowing)
        assertTrue("空页不得把卡片变成空白", overlayTexts(activity).contains("原页"))
    }

    @Test
    fun refreshContentUpdatesBodyAndFooter() {
        val activity = launch()
        val sheet = ComposeCodaSheet(activity)
        sheet.title("加载中").content { Column { Text("请稍候") } }
        sheet.show()
        settle()
        layout(activity)
        assertTrue(!overlayTexts(activity).contains("完成"))
        sheet.primaryAction("打开") { it.dismiss() }
        sheet.refreshContent { Column { Text("完成") } }
        settle()
        val texts = overlayTexts(activity)
        assertTrue("refreshContent 替换正文：$texts", texts.contains("完成"))
        assertTrue(!texts.contains("请稍候"))
        assertTrue("后补的 primaryAction 应出现：$texts", texts.contains("打开"))
        // refreshContent 只换正文并按当前字段重建页脚；已设置的 primaryAction 仍保留
        // （与旧 CodaSheet 的 rebuildFooter 同口径）。
        sheet.refreshContent { Column { Text("再来一次") } }
        settle()
        val again = overlayTexts(activity)
        assertTrue("refreshContent 再换正文：$again", again.contains("再来一次"))
        assertTrue("当前字段仍有 primaryAction：$again", again.contains("打开"))
    }

    @Test
    fun titleSubtitleRecomposeAfterRefresh() {
        val activity = launch()
        val sheet = ComposeCodaSheet(activity)
        sheet.title("a").subtitle("b").content { Column { Text("x") } }
        sheet.show()
        settle()
        layout(activity)
        sheet.subtitle("新副标题")
        settle()
        val texts = overlayTexts(activity)
        assertTrue("subtitle() 后应重组出新的副标题：$texts", texts.contains("新副标题"))
        assertTrue(!texts.contains("b"))
    }

    @Test
    fun compactModeShowsAndDismisses() {
        val activity = launch()
        val sheet = ComposeCodaSheet(activity).compact()
        sheet.title("选择工作区").secondaryAction("取消") { it.dismiss() }
        sheet.show()
        settle()
        layout(activity)
        assertTrue(sheet.isShowing)
        val texts = overlayTexts(activity)
        assertTrue("紧凑模式卡片仍渲染：$texts", texts.contains("选择工作区"))
        assertTrue("紧凑模式单副按钮也渲染：$texts", texts.contains("取消"))
        sheet.dismiss()
        waitForDismiss()
        assertTrue(overlayView(activity) == null)
    }

    @Test
    fun headerActionRenders() {
        val activity = launch()
        val sheet = ComposeCodaSheet(activity)
        sheet.title("t").headerAction("操作") { }.show()
        settle()
        layout(activity)
        assertTrue("头部操作行应渲染", overlayTexts(activity).contains("操作"))
        sheet.dismiss()
    }

    @Test
    fun handleAndActionsExposeTouchTargetsAndAccessibleDocking() {
        val activity = launch()
        var headerClicks = 0
        var intercepts = 0
        val sheet =
            ComposeCodaSheet(activity)
                .title("可展开面板")
                .headerAction("编辑") { headerClicks++ }
                .secondaryAction("取消") { it.dismiss() }
                .primaryAction("确认") { it.dismiss() }
        sheet.show()
        sheet.onCloseRequest { intercepts++ }
        layout(activity)
        composeRule.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "可展开面板")).assertExists()
        composeRule.onNodeWithText("可展开面板").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        composeRule.onNodeWithText("编辑").assertHeightIsAtLeast(48.dp).performClick()
        composeRule.onNodeWithText("取消").assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithText("确认").assertHeightIsAtLeast(48.dp)
        val handle = composeRule.onNodeWithContentDescription("面板把手")
        handle.assertHeightIsAtLeast(48.dp)
        val cardTop = handle.fetchSemanticsNode().boundsInRoot.top
        handle.performSemanticsAction(SemanticsActions.Expand)
        assertTrue(handle.fetchSemanticsNode().boundsInRoot.top < cardTop)
        handle.performSemanticsAction(SemanticsActions.Collapse)
        assertEquals(cardTop, handle.fetchSemanticsNode().boundsInRoot.top, 1f)
        handle.performSemanticsAction(SemanticsActions.Dismiss)
        assertEquals(1, headerClicks)
        assertEquals(1, intercepts)
        assertTrue(sheet.isShowing)
        sheet.dismiss(force = true)
        waitForDismiss()
    }

    @Test
    fun cardTracksDownwardDragAndSettlesBackOnCancel() {
        val activity = launch()
        val sheet = ComposeCodaSheet(activity).title("拖动面板")
        sheet.show()
        layout(activity)
        val handle = composeRule.onNodeWithContentDescription("面板把手")
        val cardTop = handle.fetchSemanticsNode().boundsInRoot.top
        handle.performTouchInput {
            down(center)
            moveBy(Offset(0f, 40.dp.toPx()))
        }
        assertTrue(handle.fetchSemanticsNode().boundsInRoot.top > cardTop)
        handle.performTouchInput { cancel() }
        assertEquals(cardTop, handle.fetchSemanticsNode().boundsInRoot.top, 1f)
        assertTrue(sheet.isShowing)
        composeRule.onNodeWithContentDescription("关闭面板").performSemanticsAction(SemanticsActions.OnClick)
        waitForDismiss()
        assertFalse(sheet.isShowing)
    }

    @Test
    fun compactHandleCanDismissButNeverExpands() {
        val activity = launch()
        val sheet = ComposeCodaSheet(activity).compact().title("紧凑面板")
        sheet.show()
        layout(activity)
        val handle = composeRule.onNodeWithContentDescription("面板把手")
        handle.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.Expand))
        handle.performSemanticsAction(SemanticsActions.Dismiss)
        waitForDismiss()
        assertFalse(sheet.isShowing)
        assertTrue(overlayView(activity) == null)
    }

    // ---------------- 纯函数：停靠/关闭阈值与旧 CodaSheet 一致 ----------------

    @Test
    fun staleDismissCannotClearNewSheet() {
        assertTrue(ComposeCodaSheet.shouldApplyDismiss(generatedAt = 7L, current = 7L))
        assertFalse(ComposeCodaSheet.shouldApplyDismiss(generatedAt = 6L, current = 7L))
    }

    @Test
    fun dockTargetThresholdsMatchLegacy() {
        val dp = { v: Float -> v }
        val card = 1000f
        val full = 3000f
        assertEquals(
            -1,
            ComposeCodaSheet.dockTarget(card - 120f, card, full, flingUp = false, flingDown = false, dp = dp),
        )
        assertEquals(
            -1,
            ComposeCodaSheet.dockTarget(card - 30f, card, full, flingUp = false, flingDown = true, dp = dp),
        )
        assertEquals(
            1,
            ComposeCodaSheet.dockTarget(card + 40f, card, full, flingUp = true, flingDown = false, dp = dp),
        )
        assertEquals(
            1,
            ComposeCodaSheet.dockTarget(
                card + (full - card) * 0.6f,
                card,
                full,
                flingUp = false,
                flingDown = false,
                dp = dp,
            ),
        )
        assertEquals(
            0,
            ComposeCodaSheet.dockTarget(
                card + (full - card) * 0.4f,
                card,
                full,
                flingUp = false,
                flingDown = false,
                dp = dp,
            ),
        )
        assertEquals(
            0,
            ComposeCodaSheet.dockTarget(card + 100f, card, full, flingUp = false, flingDown = true, dp = dp),
        )
    }

    @Test
    fun compactDismissThresholdsMatchLegacy() {
        val dp = { v: Float -> v }
        assertTrue(ComposeCodaSheet.compactShouldDismiss(translationPx = 81f, flingDown = false, dp = dp))
        assertFalse(ComposeCodaSheet.compactShouldDismiss(translationPx = 20f, flingDown = false, dp = dp))
        assertTrue(ComposeCodaSheet.compactShouldDismiss(translationPx = 20f, flingDown = true, dp = dp))
        assertFalse(ComposeCodaSheet.compactShouldDismiss(translationPx = 10f, flingDown = true, dp = dp))
    }

    @Test
    fun panelGeometryMatchesLegacyRatios() {
        assertEquals(
            610f,
            ComposeCodaSheet.panelHeightDp(fullDp = 1000f, dockProgress = 0f, compact = false).value,
            0.5f,
        )
        assertEquals(
            1000f,
            ComposeCodaSheet.panelHeightDp(fullDp = 1000f, dockProgress = 1f, compact = false).value,
            0.5f,
        )
        assertEquals(16f, ComposeCodaSheet.panelGapDp(dockProgress = 0f, compact = false).value, 0.01f)
        assertEquals(0f, ComposeCodaSheet.panelGapDp(dockProgress = 1f, compact = false).value, 0.01f)
        assertEquals(16f, ComposeCodaSheet.panelGapDp(dockProgress = 0f, compact = true).value, 0.01f)
        assertEquals(28f, ComposeCodaSheet.panelCornerDp(28f, dockProgress = 0f, compact = false).value, 0.01f)
        assertEquals(0f, ComposeCodaSheet.panelCornerDp(28f, dockProgress = 1f, compact = false).value, 0.01f)
        assertTrue(
            "紧凑模式高度自适应（Unspecified），由调用方套 max 0.72 屏",
            ComposeCodaSheet.panelHeightDp(1000f, 0f, compact = true) ==
                androidx.compose.ui.unit.Dp.Unspecified,
        )
    }

    @Test
    @Config(qualifiers = "zh-rCN-w360dp-h410dp-notnight-440dpi")
    fun shortRegularSheetResetsScrollOnNavigationButNotRefresh() {
        checkShortSheetNavigation(compact = false)
    }

    @Test
    @Config(qualifiers = "zh-rCN-w360dp-h410dp-notnight-440dpi")
    fun shortCompactSheetResetsScrollOnNavigationButNotRefresh() {
        checkShortSheetNavigation(compact = true)
    }

    private fun checkShortSheetNavigation(compact: Boolean) {
        val activity = launch()
        val sheet = ComposeCodaSheet(activity)
        if (compact) sheet.compact()
        sheet.content { repeat(40) { Text("A $it") } }.show()
        layout(activity)

        val panel = composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
        val handle = composeRule.onNodeWithContentDescription("面板把手")

        fun offset() = panel.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()

        composeRule.onNodeWithText("A 30").performScrollTo().assertIsDisplayed()
        handle.assertIsNotDisplayed()
        val scrolled = offset()
        assertTrue(scrolled > 0f)

        sheet.refreshContent { repeat(40) { Text("更新 $it") } }
        composeRule.onNodeWithText("更新 30").assertIsDisplayed()
        assertEquals("同页刷新应保留滚动位置", scrolled, offset(), 0f)

        sheet.navigate { content { repeat(40) { Text("B $it") } } }
        assertEquals("换页应从顶部开始", 0f, offset(), 0f)
        handle.assertIsDisplayed()
        composeRule.onNodeWithText("B 0").assertIsDisplayed()
    }

    @Test
    fun shortCompactSheetScrollsFocusedInputAndBothActionsAboveIme() {
        checkShortSheet(compact = true)
    }

    @Test
    fun shortRegularSheetScrollsHeaderInputAndStackedActionsAboveIme() {
        checkShortSheet(compact = false)
    }

    private fun checkShortSheet(compact: Boolean) {
        val activity = launch()
        val dm = activity.resources.displayMetrics
        lateinit var view: View
        val clicks = mutableListOf<String>()
        val primary = "提交这份回答并继续完成任务"
        val secondary = "拒绝这次请求并返回上一页"
        val sheet =
            ComposeCodaSheet(activity)
                .title("请填写补充信息")
                .headerAction("编辑选项") { clicks += "edit" }
                .content {
                    view = LocalView.current
                    repeat(4) { Text("问题 $it") }
                    SettingsSheetField("", {}, placeholder = "自由回答")
                }.primaryAction(primary) { clicks += "submit" }
                .secondaryAction(secondary) { clicks += "reject" }
        if (compact) sheet.compact()
        sheet.show()
        layout(activity)
        val field = composeRule.onNodeWithText("自由回答")
        field.performScrollTo().performClick().assertIsFocused()
        for (remaining in listOf(220, 170, 160)) {
            val top = (24 * dm.density).toInt()
            val bottom = top + (remaining * dm.density).toInt()
            val insets =
                WindowInsetsCompat
                    .Builder()
                    .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, top, 0, 0))
                    .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, (48 * dm.density).toInt()))
                    .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, view.height - bottom))
                    .setVisible(WindowInsetsCompat.Type.ime(), true)
                    .build()
            composeRule.runOnIdle { ViewCompat.dispatchApplyWindowInsets(view, insets) }
            settle()
            val bounds =
                field
                    .assertIsFocused()
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .boundsInRoot
            assertTrue("$remaining dp: $bounds", bounds.height >= 56 * dm.density)
            assertTrue("input clear of bars and IME: $bounds", bounds.top >= top - 1 && bounds.bottom <= bottom + 1)
        }
        composeRule
            .onNodeWithText("编辑选项")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        val reject = composeRule.onNodeWithText(secondary)
        val submit = composeRule.onNodeWithText(primary)
        reject
            .performScrollTo()
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        submit
            .performScrollTo()
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        assertTrue(reject.fetchSemanticsNode().boundsInRoot.bottom <= submit.fetchSemanticsNode().boundsInRoot.top)
        assertEquals(listOf("edit", "reject", "submit"), clicks)
    }

    @Test
    fun compactMaxHeightUsesDpWithoutDoubleConversion() {
        assertEquals(720f, ComposeCodaSheet.compactMaxHeightDp(1000f).value, 0.5f)
        assertEquals(141.12f, ComposeCodaSheet.compactMaxHeightDp(196f).value, 0.05f)
    }

    @Test
    fun dismissCallbackRegisteredDuringExitOnlyFiresNextLifecycle() {
        val activity = launch()
        val sheet = ComposeCodaSheet(activity)
        val fired = mutableListOf<String>()
        sheet.title("t").onDismiss { fired += "old" }.show()
        settle()
        layout(activity)
        sheet.dismiss()
        sheet.onDismiss { fired += "new" }
        waitForDismiss()
        assertEquals(listOf("old"), fired)
        sheet.show()
        settle()
        layout(activity)
        sheet.dismiss()
        waitForDismiss()
        assertEquals(listOf("old", "new"), fired)
    }

    @Test
    fun showingDuringExitFiresOldDismissOnceAndKeepsNewSheet() {
        val activity = launch()
        val sheet = ComposeCodaSheet(activity)
        var fired = 0
        sheet.title("旧页").onDismiss { fired++ }.show()
        settle()
        layout(activity)
        sheet.dismiss()
        sheet.title("新页").show()
        settle()
        layout(activity)
        assertEquals("show 在退出期抢先时旧回调只应补发一次", 1, fired)
        assertTrue(sheet.isShowing)
        assertTrue("新浮层应显示新页：${overlayTexts(activity)}", overlayTexts(activity).contains("新页"))
        sheet.dismiss()
        waitForDismiss()
        assertEquals("旧清理不应再次触发", 1, fired)
    }

    @Test
    fun navigateIncrementsNavKeyOnceWhileRefreshKeepsIt() {
        val activity = launch()
        val sheet = ComposeCodaSheet(activity)

        fun navKey(): Int {
            val f = ComposeCodaSheet::class.java.getDeclaredField("pageState")
            f.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val state = f.get(sheet) as androidx.compose.runtime.MutableState<ComposeCodaSheet.PageSpec>
            return state.value.navKey
        }
        sheet.title("第一页").content { Column { Text("一") } }.show()
        settle()
        layout(activity)
        val before = navKey()
        sheet.title("第一页更新")
        settle()
        assertEquals("原地更新字段不改 navKey，避免整卡换页动画", before, navKey())
        sheet.navigate { title("第二页") }
        settle()
        assertEquals("正常换页 navKey 只加一", before + 1, navKey())
        val afterNavigate = navKey()
        sheet.navigate { }
        settle()
        assertEquals("空页回滚不触发换页", afterNavigate, navKey())
        assertTrue(overlayTexts(activity).contains("第二页"))
    }

    @Test
    fun blurKeyIsSheetScrim() {
        assertEquals("blur_sheet_scrim", SettingsStore.KEY_BLUR_SHEET_SCRIM)
    }
}
