package com.coda.mobileui

import com.coda.mobileui.SettingsStore.Companion.ACCENT_COLORS
import com.coda.mobileui.SettingsStore.Companion.ACCENT_NAMES
import com.coda.mobileui.SettingsStore.Companion.ACCENT_THEMES
import com.coda.mobileui.SettingsStore.Companion.CODE_FONT_SIZES
import com.coda.mobileui.SettingsStore.Companion.CODE_FONT_SIZE_NAMES
import com.coda.mobileui.SettingsStore.Companion.FONT_SCALES
import com.coda.mobileui.SettingsStore.Companion.FONT_SCALE_NAMES
import com.coda.mobileui.SettingsStore.Companion.nearestAccentIndex
import com.coda.mobileui.SettingsStore.Companion.requireSameSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 并列列表的下标对齐自检（#895）。
 *
 * accentName() / iconSlot / fontScaleName() / codeFontSizeName() 都按同一下标去取
 * 另一份列表；只往一处加条目就会静默错位，表现为主色名与颜色对不上、图标套件错档。
 * SettingsStore 构造时调用 requireSameSize 兜底，这里覆盖判定本身与当前数据。
 */
class SettingsStoreAccentPaletteTest {
    @Test
    fun accentListsAreIndexAligned() {
        assertEquals(ACCENT_NAMES.size, ACCENT_COLORS.size)
        assertEquals(ACCENT_COLORS.size, ACCENT_THEMES.size)
        assertTrue(ACCENT_NAMES.isNotEmpty())
    }

    @Test
    fun fontListsAreIndexAligned() {
        assertEquals(FONT_SCALES.size, FONT_SCALE_NAMES.size)
        assertEquals(CODE_FONT_SIZES.size, CODE_FONT_SIZE_NAMES.size)
    }

    @Test
    fun requireSameSizeAcceptsEqualLists() {
        requireSameSize("names" to 8, "colors" to 8, "themes" to 8)
    }

    @Test
    fun requireSameSizeRejectsNameAddedWithoutTheme() {
        val error =
            assertThrows(IllegalArgumentException::class.java) {
                requireSameSize("names" to 9, "colors" to 8, "themes" to 8)
            }
        assertTrue(error.message.orEmpty().contains("names=9"))
    }

    @Test
    fun requireSameSizeRejectsThemeAddedWithoutColor() {
        assertThrows(IllegalArgumentException::class.java) {
            requireSameSize("names" to 8, "colors" to 8, "themes" to 9)
        }
    }

    @Test
    fun requireSameSizeRejectsFontScaleWithoutName() {
        assertThrows(IllegalArgumentException::class.java) {
            requireSameSize("FONT_SCALES" to 5, "FONT_SCALE_NAMES" to 4)
        }
    }

    /** 每个色板下标都能被 nearestAccentIndex 还原，落盘的下标不会指向别的颜色。 */
    @Test
    fun everyAccentIsReachable() {
        ACCENT_COLORS.forEachIndexed { index, color ->
            assertEquals(index, nearestAccentIndex(color))
        }
    }
}
