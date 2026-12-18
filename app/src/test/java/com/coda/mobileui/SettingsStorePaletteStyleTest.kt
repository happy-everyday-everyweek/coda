package com.coda.mobileui

import com.coda.mobileui.SettingsStore.Companion.ACCENT_COLORS
import com.coda.mobileui.SettingsStore.Companion.accentArgb
import com.coda.palette.PaletteStyle
import com.coda.palette.SeedPaletteGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自定义种子色与配色风格（#1104 第 2/4 步）。
 *
 * 钉住三件与「不再吸附到 8 档」直接相关的事：
 * 1. 自定义十六进制色值能被解析成不透明种子色（存得进去就解得出来）；
 * 2. 任意种子色的主色不再等于 8 档预设之一（不再吸附）；
 * 3. 切风格后同一颗种子的色板确实不同。
 */
class SettingsStorePaletteStyleTest {
    @Test
    fun accentArgbParsesSixDigitHex() {
        assertEquals(0xFF3A7BD5.toInt(), accentArgb("#3A7BD5"))
        assertEquals(0xFF3A7BD5.toInt(), accentArgb("3A7BD5"))
        assertEquals(0xFF3A7BD5.toInt(), accentArgb(" #3a7bd5 "))
    }

    @Test
    fun accentArgbDoesNotExpandThreeDigitShorthand() {
        // 3 位缩写由输入页先展开成 6 位再落盘（pickCustomAccent），存储层只认 6 位；
        // normalizeHex 同样只认 6 位，两处规则保持一致。
        assertNull(accentArgb("#FFF"))
        assertNull(accentArgb("abc"))
    }

    @Test
    fun accentArgbDropsAlphaFromEightDigitValue() {
        assertEquals(0xFF3A7BD5.toInt(), accentArgb("#FF3A7BD5"))
    }

    @Test
    fun accentArgbRejectsInvalidValues() {
        assertNull(accentArgb(""))
        assertNull(accentArgb("#"))
        assertNull(accentArgb("zzzzzz"))
        assertNull(accentArgb("#12345"))
        assertNull(accentArgb("#1234567"))
    }

    @Test
    fun accentArgbAlwaysProducesOpaqueColor() {
        // 主题色不带透明度：无论输入是 6 位还是 8 位，种子色都是不透明的。
        assertEquals(0xFF, (accentArgb("#123456")!! ushr 24) and 0xFF)
    }

    @Test
    fun customSeedPrimaryIsNotSnappedToAPreset() {
        // issue 的验收：选 #3A7BD5 不再吸附到 8 档之一。
        val primary = SeedPaletteGenerator.generate(0xFF3A7BD5.toInt(), PaletteStyle.DEFAULT, false).primary
        assertFalse(
            "自定义种子色的主色不应等于任何预设成品色：${Integer.toHexString(primary)}",
            ACCENT_COLORS.contains(primary),
        )
    }

    @Test
    fun differentStylesProduceDifferentPrimaries() {
        val seed = 0xFF3A7BD5.toInt()
        val primaries = PaletteStyle.entries.map { SeedPaletteGenerator.generate(seed, it, false).primary }
        // 至少 TonalSpot / Vibrant / Expressive / Neutral / Monochrome 五种风格两两不同。
        val required =
            listOf(
                PaletteStyle.TONAL_SPOT,
                PaletteStyle.VIBRANT,
                PaletteStyle.EXPRESSIVE,
                PaletteStyle.NEUTRAL,
                PaletteStyle.MONOCHROME,
            )
        assertEquals(5, required.map { SeedPaletteGenerator.generate(seed, it, false).primary }.distinct().size)
        assertNotEquals(primaries.distinct().size, 1)
    }

    @Test
    fun styleIdRoundTripsAndUnknownFallsBackToDefault() {
        PaletteStyle.entries.forEach { style ->
            assertEquals(style, PaletteStyle.fromId(style.id))
        }
        assertEquals(PaletteStyle.DEFAULT, PaletteStyle.fromId(null))
        assertEquals(PaletteStyle.DEFAULT, PaletteStyle.fromId(""))
        assertEquals(PaletteStyle.DEFAULT, PaletteStyle.fromId("no_such_style"))
    }

    @Test
    fun styleIdsAreUniqueAndStable() {
        val ids = PaletteStyle.entries.map { it.id }
        assertEquals(ids.size, ids.distinct().size)
        // id 是持久化标识，一旦发布不能改：这里钉住当前值，改动必须是有意的。
        assertEquals(
            listOf(
                "tonal_spot",
                "vibrant",
                "expressive",
                "neutral",
                "monochrome",
                "fidelity",
                "content",
                "rainbow",
                "fruit_salad",
            ),
            ids,
        )
    }

    @Test
    fun everyStyleHasNameAndDescription() {
        PaletteStyle.entries.forEach { style ->
            assertTrue(PaletteStyleLabels.name(style).isNotBlank())
            assertTrue(PaletteStyleLabels.description(style).isNotBlank())
        }
        val names = PaletteStyle.entries.map { PaletteStyleLabels.name(it) }
        assertEquals(names.size, names.distinct().size)
    }
}
