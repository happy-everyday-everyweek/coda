package com.coda.mobileui

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 设置行最小高度（#1103）：单行 56dp / 带副标题 72dp，随 fontScale 放大，下限 48dp。
 */
class SettingsRowHeightTest {
    @Test
    fun singleLineDefaultIs56dp() {
        assertEquals(56f, SettingsRowHeight.minHeightDp(twoLine = false, fontScale = 1f), 0.001f)
    }

    @Test
    fun twoLineDefaultIs72dp() {
        assertEquals(72f, SettingsRowHeight.minHeightDp(twoLine = true, fontScale = 1f), 0.001f)
    }

    @Test
    fun scalesWithFontScale() {
        assertEquals(84f, SettingsRowHeight.minHeightDp(twoLine = false, fontScale = 1.5f), 0.001f)
        assertEquals(108f, SettingsRowHeight.minHeightDp(twoLine = true, fontScale = 1.5f), 0.001f)
    }

    @Test
    fun neverShrinksBelow48dpFloor() {
        // 字号调小时 56 * 0.8 = 44.8、72 * 0.5 = 36，都应被下限托回 48。
        assertEquals(48f, SettingsRowHeight.minHeightDp(twoLine = false, fontScale = 0.8f), 0.001f)
        assertEquals(48f, SettingsRowHeight.minHeightDp(twoLine = true, fontScale = 0.5f), 0.001f)
    }

    @Test
    fun convertsDpToPixelsWithRounding() {
        assertEquals(112, SettingsRowHeight.minHeightPx(twoLine = false, fontScale = 1f, density = 2f))
        assertEquals(216, SettingsRowHeight.minHeightPx(twoLine = true, fontScale = 1f, density = 3f))
        // 84dp * 2.625 = 220.5px -> 221（四舍五入，不截断）
        assertEquals(221, SettingsRowHeight.minHeightPx(twoLine = false, fontScale = 1.5f, density = 2.625f))
    }
}
