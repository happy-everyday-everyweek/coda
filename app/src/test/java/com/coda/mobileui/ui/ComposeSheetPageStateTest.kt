package com.coda.mobileui.ui

import androidx.activity.ComponentActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * ComposeCodaSheet 换页后的页描述状态（#1136 OCR high「navigate 回调丢失」核实）。
 *
 * 不需要组合/backdrop：直接验证 navigate() 之后 commitPage() 写入 pageState 的
 * PageSpec 带着 primary/secondary/header 三组 actionBlock，并且调它们真的会触发回调。
 * 这推翻「navigate 后页脚按钮回调丢失」的结论（fresh 只用于 isDefined 判断）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ComposeSheetPageStateTest {
    private fun ComposeCodaSheet.markShowing() {
        val f = ComposeCodaSheet::class.java.getDeclaredField("isShowing")
        f.isAccessible = true
        f.setBoolean(this, true)
    }

    private fun ComposeCodaSheet.isShowingNow(): Boolean {
        val f = ComposeCodaSheet::class.java.getDeclaredField("isShowing")
        f.isAccessible = true
        return f.getBoolean(this)
    }

    private fun ComposeCodaSheet.pageSpec(): ComposeCodaSheet.PageSpec {
        val f = ComposeCodaSheet::class.java.getDeclaredField("pageState")
        f.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val state = f.get(this) as androidx.compose.runtime.MutableState<ComposeCodaSheet.PageSpec>
        return state.value
    }

    @Test
    fun navigateKeepsActionBlocksInCommittedPage() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val sheet = ComposeCodaSheet(activity)
        sheet.title("第一页").content { }
        sheet.markShowing()
        var primary = 0
        var secondary = 0
        var header = 0
        sheet.navigate {
            title("第二页")
            headerAction("操作") { header++ }
            primaryAction("确认") { primary++ }
            secondaryAction("取消") { secondary++ }
        }
        val spec = sheet.pageSpec()
        assertEquals("第二页", spec.title)
        assertNotNull("navigate 后 headerActionBlock 必须进 pageState", spec.headerActionBlock)
        assertNotNull("navigate 后 primaryBlock 必须进 pageState", spec.primaryBlock)
        assertNotNull("navigate 后 secondaryBlock 必须进 pageState", spec.secondaryBlock)
        spec.headerActionBlock?.invoke(sheet)
        spec.primaryBlock?.invoke(sheet)
        spec.secondaryBlock?.invoke(sheet)
        assertEquals(1, header)
        assertEquals(1, primary)
        assertEquals(1, secondary)
    }

    @Test
    fun navigateWithOnlyPrimaryActionIsDefinedAndCommitsTheBlock() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val sheet = ComposeCodaSheet(activity)
        sheet.title("第一页").content { }.also { it.markShowing() }
        var clicks = 0
        // 只设 primaryAction（不设标题/正文）：isDefined 必须为真，不能把旧页顶回来。
        sheet.navigate { primaryAction("确认") { clicks++ } }
        val spec = sheet.pageSpec()
        assertEquals("确认", spec.primaryText)
        assertNotNull(spec.primaryBlock)
        assertTrue("旧页标题应被换掉", spec.title == null)
        spec.primaryBlock?.invoke(sheet)
        assertEquals(1, clicks)
    }

    @Test
    fun closeRequestInterceptsDismissUnlessForced() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val sheet = ComposeCodaSheet(activity)
        var intercepted = 0
        sheet
            .title("第一页")
            .content { }
            .onCloseRequest { intercepted++ }
            .also { it.markShowing() }
        // 用户手势（遮罩/返回/下拉）先问当前页：接管时卡片不关。
        sheet.dismiss()
        assertEquals(1, intercepted)
        assertTrue("被当前页接管时卡片必须还开着", sheet.isShowingNow())
        // 程序性关闭（force = true）绕过接管，真的收起。
        sheet.dismiss(force = true)
        assertEquals(1, intercepted)
        assertTrue("force 关闭必须真的收起卡片", !sheet.isShowingNow())
    }

    @Test
    fun navigateResetsCloseRequestAndRollbackRestoresIt() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val sheet = ComposeCodaSheet(activity)
        var intercepted = 0
        sheet
            .title("第一页")
            .content { }
            .onCloseRequest { intercepted++ }
            .also { it.markShowing() }
        // 空页 navigate 回滚：视觉上回到旧页，旧页的关闭接管也必须带回来。
        sheet.navigate { }
        assertEquals("第一页", sheet.pageSpec().title)
        sheet.dismiss()
        assertEquals("回滚后旧页仍应接管关闭手势", 1, intercepted)
        assertTrue(sheet.isShowingNow())
        // 正常换页：接管不带到下一页；没接管时 dismiss 直接关卡片。
        sheet.navigate { title("第二页") }
        assertEquals("第二页", sheet.pageSpec().title)
        assertTrue("换页后 onCloseRequest 必须复位", sheet.dockCloseRequestOrNull() == null)
        sheet.dismiss()
        assertEquals("换页后关闭手势不应再落到旧页", 1, intercepted)
        assertTrue(!sheet.isShowingNow())
    }

    private fun ComposeCodaSheet.dockCloseRequestOrNull(): (() -> Unit)? {
        val f = ComposeCodaSheet::class.java.getDeclaredField("onCloseRequestBlock")
        f.isAccessible = true
        return f.get(this) as (() -> Unit)?
    }
}
