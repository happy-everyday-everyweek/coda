package com.coda.mobileui

import com.coda.mobileui.SettingsStore.Companion.normalizeHex
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 自定义主色色值的归一化（#896）。
 *
 * 旧实现拿原始输入直接与 `^#?[0-9a-fA-F]{6}$` 比：`#aabbcc` 能过，但粘贴带空白的
 * `" #AABBCC "`、8 位 `#AARRGGBB` 会被静默存成空串——用户以为颜色已生效，实际回退到
 * 色板主色。这里把「先归一化再校验」的行为钉住。
 */
class SettingsStoreAccentHexTest {
    @Test
    fun keepsPlainSixDigitValue() {
        assertEquals("#6750A4", normalizeHex("#6750A4"))
    }

    @Test
    fun addsPrefixWhenMissing() {
        assertEquals("#6750A4", normalizeHex("6750A4"))
    }

    @Test
    fun uppercasesLowercaseInput() {
        assertEquals("#AABBCC", normalizeHex("#aabbcc"))
    }

    @Test
    fun trimsSurroundingWhitespace() {
        // 旧实现会因为首尾空白与 ^...$ 不匹配而丢掉整个值。
        assertEquals("#AABBCC", normalizeHex(" #aabbcc "))
        assertEquals("#AABBCC", normalizeHex("\n#AABBCC\t"))
    }

    @Test
    fun dropsAlphaFromEightDigitValue() {
        // #AARRGGBB：alpha 不进主题色，取后 6 位。
        assertEquals("#AABBCC", normalizeHex("#FFAABBCC"))
        assertEquals("#AABBCC", normalizeHex("#ffaabbcc"))
        assertEquals("#AABBCC", normalizeHex("FFAABBCC"))
    }

    @Test
    fun rejectsMalformedValues() {
        assertEquals("", normalizeHex(""))
        assertEquals("", normalizeHex("   "))
        assertEquals("", normalizeHex("#"))
        assertEquals("", normalizeHex("#12345"))
        assertEquals("", normalizeHex("#1234567"))
        assertEquals("", normalizeHex("#123456789"))
        assertEquals("", normalizeHex("#GGGGGG"))
        assertEquals("", normalizeHex("rgb(1,2,3)"))
        // 只去掉一个前导 #；`##` 剩下来的部分不是合法色值。
        assertEquals("", normalizeHex("##123456"))
    }

    @Test
    fun rejectsSevenDigitValueInsteadOfTruncating() {
        // 7 位既不按 6 位收，也不当 8 位截断：长度既不是 6 也不是 8，直接拒收。
        assertEquals("", normalizeHex("#1234567"))
    }

    @Test
    fun normalizationIsIdempotent() {
        // getter 会把已存的值再归一一次，重复归一必须稳定，否则读一次就变一次。
        val once = normalizeHex(" #ffaabbcc ")
        assertEquals("#AABBCC", once)
        assertEquals(once, normalizeHex(once))
    }
}
