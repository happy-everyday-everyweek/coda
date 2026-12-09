package com.coda.mobileui

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 固定键内存快照的行为（OCR #898）。
 *
 * `SettingsStore` 的 getter 现在只读这份快照，setter 写回快照再落盘；
 * 这里钉住「默认值 / 类型回退 / 写后即读」几条，避免快照层在空表或类型不符时
 * 把非法值当成默认值返回给调用方。
 */
class SettingsMemoryCacheTest {
    @Test
    fun emptyCacheReturnsDefaults() {
        val cache = SettingsMemoryCache()
        assertEquals(-1, cache.getInt("missing", -1))
        assertEquals(true, cache.getBoolean("missing", true))
        assertEquals("fallback", cache.getString("missing", "fallback"))
    }

    @Test
    fun readsSeededValuesWithTheirTypes() {
        val cache =
            SettingsMemoryCache(
                mapOf(
                    "theme" to 2,
                    "flag" to true,
                    "name" to "coda",
                ),
            )
        assertEquals(2, cache.getInt("theme", 0))
        assertEquals(true, cache.getBoolean("flag", false))
        assertEquals("coda", cache.getString("name", ""))
    }

    @Test
    fun ignoresNullSeededValuesAndFallsBackToDefault() {
        val cache =
            SettingsMemoryCache(
                mapOf(
                    "theme" to null,
                    "flag" to null,
                ),
            )
        assertEquals(0, cache.getInt("theme", 0))
        assertEquals(false, cache.getBoolean("flag", false))
    }

    @Test
    fun putIsVisibleToLaterReads() {
        val cache = SettingsMemoryCache()
        cache.put("theme", 1)
        cache.put("flag", false)
        cache.put("name", "workspace")
        assertEquals(1, cache.getInt("theme", 2))
        assertEquals(false, cache.getBoolean("flag", true))
        assertEquals("workspace", cache.getString("name", ""))
    }

    @Test
    fun putOverwritesPreviousValue() {
        val cache = SettingsMemoryCache(mapOf("theme" to 0))
        cache.put("theme", 2)
        assertEquals(2, cache.getInt("theme", 0))
    }

    @Test
    fun wrongTypeFallsBackToDefaultInsteadOfCrashing() {
        // 键存在但类型不符时按默认值收口，避免把 String 强转成 Int 抛 ClassCastException。
        val cache = SettingsMemoryCache(mapOf("theme" to "2"))
        assertEquals(7, cache.getInt("theme", 7))
        assertEquals(false, cache.getBoolean("theme", false))
    }
}
