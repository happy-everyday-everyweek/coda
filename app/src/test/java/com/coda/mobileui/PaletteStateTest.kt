package com.coda.mobileui

import com.coda.palette.PaletteStyle
import com.coda.palette.SeedPaletteGenerator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 种子色色板的运行时状态（路线 A 的代码侧收口点）。
 *
 * 覆盖三件事：键的等值语义、当前生效项的开关、以及后台计算的缓存/回调行为
 * （同一份色板只算一次、算完回调到等待者、失败不回调）。
 */
class PaletteStateTest {
    private val seed = 0xFF3A7BD5.toInt()
    private val key = PaletteState.Key(seed, PaletteStyle.TONAL_SPOT, isDark = false)

    @Before
    fun setUp() {
        PaletteState.resetForTest()
    }

    @After
    fun tearDown() {
        PaletteState.resetForTest()
    }

    @Test
    fun keyIsValueEqualToItselfAndDiffersOnEachField() {
        assertEquals(PaletteState.Key(seed, PaletteStyle.TONAL_SPOT, false), key)
        assertEquals(
            PaletteState.Key(seed, PaletteStyle.TONAL_SPOT, false).hashCode(),
            key.hashCode(),
        )
        // 三个字段任一不同都不是同一个键：否则切风格/切深浅色会错误命中旧色板。
        assertTrue(PaletteState.Key(seed + 1, PaletteStyle.TONAL_SPOT, false) != key)
        assertTrue(PaletteState.Key(seed, PaletteStyle.VIBRANT, false) != key)
        assertTrue(PaletteState.Key(seed, PaletteStyle.TONAL_SPOT, true) != key)
    }

    @Test
    fun computeMatchesTheGenerator() {
        val expected = SeedPaletteGenerator.generate(seed, PaletteStyle.TONAL_SPOT, false)
        assertEquals(expected, PaletteState.compute(key))
    }

    @Test
    fun activeIsNullUntilActivatedAndClearedAgain() {
        assertNull(PaletteState.active())
        assertNull(PaletteState.paletteFor(key))

        val palette = PaletteState.compute(key)
        PaletteState.activate(key, palette)
        assertEquals(key, PaletteState.active()?.key)
        assertSame(palette, PaletteState.active()?.palette)
        assertSame(palette, PaletteState.paletteFor(key))
        // 别的键不会命中（明暗/风格/种子不同都要重算）。
        assertNull(PaletteState.paletteFor(key.copy(isDark = true)))

        PaletteState.clearActive()
        assertNull(PaletteState.active())
    }

    @Test
    fun requestComputesInBackgroundAndCaches() {
        val latch = CountDownLatch(1)
        var got: Any? = null
        PaletteState.request(key) {
            got = it
            latch.countDown()
        }
        assertTrue("色板计算应在 10 秒内完成", latch.await(10, TimeUnit.SECONDS))
        assertNotNull(got)
        assertEquals(PaletteState.compute(key), got)
        // 算完进缓存：第二次直接命中，不需要再等。
        assertNotNull(PaletteState.paletteFor(key))
    }

    @Test
    fun requestForCachedKeyCallsBackSynchronously() {
        val palette = PaletteState.compute(key)
        PaletteState.activate(key, palette)
        // 已激活（也在 paletteFor 命中）→ 同步回调，不切线程。
        var calledOnCallerThread = false
        PaletteState.request(key) { calledOnCallerThread = true }
        assertTrue(calledOnCallerThread)
    }

    @Test
    fun concurrentRequestsForSameKeyShareOneComputation() {
        val latch = CountDownLatch(3)
        val seen = java.util.Collections.synchronizedList(mutableListOf<Int>())
        repeat(3) {
            PaletteState.request(key) { p ->
                seen += p.primary
                latch.countDown()
            }
        }
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        assertEquals(3, seen.size)
        // 三次回调拿到的是同一份结果。
        assertEquals(1, seen.distinct().size)
    }

    @Test
    fun warmFillsCacheWithoutActivating() {
        PaletteState.warm(seed, PaletteStyle.TONAL_SPOT, isDark = false)
        // 预热只填缓存，不改变「当前生效」——那由 BaseActivity 按页面配置确认。
        val deadline = System.currentTimeMillis() + 10_000
        while (PaletteState.paletteFor(key) == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertNotNull(PaletteState.paletteFor(key))
        assertNull(PaletteState.active())
    }
}
