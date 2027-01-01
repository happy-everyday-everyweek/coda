package com.coda.mobileui.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 文件页操作区的排版判定（#1005）。
 *
 * 双栏成为默认布局后，手机每栏只有半屏宽；两个带图标的动作横排会把文字压成
 * 省略号。这条用例锁定「窄了就竖排」的边界，避免以后调阈值时把手机又排回横排。
 */
class FilesActionAreaTest {
    @Test
    fun `narrow pane stacks the actions`() {
        // 手机双栏：整屏约 1080px，扣掉页边距后每栏约 520px，小于 300dp 阈值。
        assertTrue(actionAreaStacks(availablePx = 520, stackBelowPx = 780))
    }

    @Test
    fun `wide pane keeps actions side by side`() {
        assertFalse(actionAreaStacks(availablePx = 1080, stackBelowPx = 780))
    }

    @Test
    fun `exactly at the threshold stays horizontal`() {
        assertFalse(actionAreaStacks(availablePx = 780, stackBelowPx = 780))
    }

    @Test
    fun `unmeasured width does not flip the layout`() {
        // 未测量时 MeasureSpec 可能给 0；不能因为一次 0 宽就把操作区改成竖排并留下状态。
        assertFalse(actionAreaStacks(availablePx = 0, stackBelowPx = 780))
    }

    @Test
    fun `empty copy appears only after the directory finishes loading`() {
        assertNull(filesEmptyMessage(fileCount = null, loading = true))
        assertNull(filesEmptyMessage(fileCount = null, loading = false))
        assertNull(filesEmptyMessage(fileCount = 0, loading = true))
        assertNull(filesEmptyMessage(fileCount = 2, loading = false))
        assertEquals("此目录下没有文件", filesEmptyMessage(fileCount = 0, loading = false))
    }
}
