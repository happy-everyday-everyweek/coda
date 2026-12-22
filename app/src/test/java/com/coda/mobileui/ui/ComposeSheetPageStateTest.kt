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
}
