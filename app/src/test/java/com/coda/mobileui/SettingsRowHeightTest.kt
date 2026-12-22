package com.coda.mobileui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 设置行最小高度（#1103）：无副标题 56dp / 带副标题 72dp，随 fontScale 放大，下限 48dp。
 *
 * 运行时基础值来自 values/dimens.xml（XML 与代码共用），这里既验证缩放/下限算法，
 * 也检查 dimens 与 [SettingsRowHeight] 里的规范数字没有漂移。
 */
class SettingsRowHeightTest {
    @Test
    fun noSecondaryDefaultIs56() {
        assertEquals(56, SettingsRowHeight.scaledMinHeightPx(basePx = 56, fontScale = 1f, floorPx = 48))
    }

    @Test
    fun withSecondaryDefaultIs72() {
        assertEquals(72, SettingsRowHeight.scaledMinHeightPx(basePx = 72, fontScale = 1f, floorPx = 48))
    }

    @Test
    fun scalesWithFontScale() {
        assertEquals(84, SettingsRowHeight.scaledMinHeightPx(basePx = 56, fontScale = 1.5f, floorPx = 48))
        assertEquals(108, SettingsRowHeight.scaledMinHeightPx(basePx = 72, fontScale = 1.5f, floorPx = 48))
    }

    @Test
    fun neverShrinksBelowFloor() {
        // 字号调小时 56 * 0.8 = 44.8、72 * 0.5 = 36，都应被下限托回 48。
        assertEquals(48, SettingsRowHeight.scaledMinHeightPx(basePx = 56, fontScale = 0.8f, floorPx = 48))
        assertEquals(48, SettingsRowHeight.scaledMinHeightPx(basePx = 72, fontScale = 0.5f, floorPx = 48))
    }

    @Test
    fun roundsPixelsAtRealDensity() {
        // 56dp * 2.75 = 154px；放大 1.5 倍 = 231px；下限 48dp * 2.75 = 132px。
        assertEquals(154, SettingsRowHeight.scaledMinHeightPx(basePx = 154, fontScale = 1f, floorPx = 132))
        assertEquals(231, SettingsRowHeight.scaledMinHeightPx(basePx = 154, fontScale = 1.5f, floorPx = 132))
        assertEquals(132, SettingsRowHeight.scaledMinHeightPx(basePx = 154, fontScale = 0.5f, floorPx = 132))
    }

    @Test
    fun dimensMatchCanonicalNumbers() {
        val candidates =
            listOf(
                File("src/main/res/values/dimens.xml"),
                File("app/src/main/res/values/dimens.xml"),
            )
        val file =
            candidates.firstOrNull { it.isFile }
                ?: error("dimens.xml not found from ${File(".").absolutePath}")
        val text = file.readText()

        fun assertDimen(
            name: String,
            valueDp: Int,
        ) {
            assertTrue(
                "missing <dimen name=\"$name\">$valueDp" + "dp</dimen>",
                text.contains("<dimen name=\"$name\">$valueDp" + "dp</dimen>"),
            )
        }
        assertDimen("settings_row_min_height_single", SettingsRowHeight.SINGLE_LINE_DP.toInt())
        assertDimen("settings_row_min_height_two_line", SettingsRowHeight.TWO_LINE_DP.toInt())
        assertDimen("touch_min", SettingsRowHeight.FLOOR_DP.toInt())
    }
}
