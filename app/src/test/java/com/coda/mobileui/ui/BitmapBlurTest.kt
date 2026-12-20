package com.coda.mobileui.ui

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 遮罩背景模糊的纯逻辑约定（#1105）。
 *
 * 这些常数和运算决定了用户真正看到的东西：降采样倍数太小则模糊没意义、
 * 太大则内存与耗时都上去；回落色一旦改动，截图失败时的观感就和旧版对不上。
 */
class BitmapBlurTest {
    @Test
    fun downsampleKeepsAtLeastOnePixel() {
        // 极窄/极矮的窗口整除后是 0，createBitmap(0, …) 会直接抛异常。
        assertEquals(1 to 1, BitmapBlur.downsampleSize(4, 4))
        assertEquals(1 to 1, BitmapBlur.downsampleSize(1, 1))
        assertEquals(1 to 1, BitmapBlur.downsampleSize(7, 9))
    }

    @Test
    fun downsampleRejectsInvalidSize() {
        assertNull(BitmapBlur.downsampleSize(0, 100))
        assertNull(BitmapBlur.downsampleSize(100, 0))
        assertNull(BitmapBlur.downsampleSize(-4, 100))
        assertNull(BitmapBlur.downsampleSize(100, 100, factor = 0))
    }

    @Test
    fun downsampleIsEighthOfSource() {
        // 1080x2400 的典型手机屏 → 135x300，内存是全分辨率的 1/64。
        assertEquals(135 to 300, BitmapBlur.downsampleSize(1080, 2400))
    }

    @Test
    fun fallbackDimMatchesLegacyScrim() {
        // 改造前遮罩就是 0x88000000：截图失败时必须还是这个颜色。
        assertEquals(0x88000000.toInt(), BitmapBlur.FALLBACK_DIM)
    }

    @Test
    fun blurDimIsLighterThanFallback() {
        // 模糊已经压暗了背景，再叠旧版那么重的黑会糊成一片。
        val blurAlpha = (BitmapBlur.BLUR_DIM ushr 24) and 0xFF
        val fallbackAlpha = (BitmapBlur.FALLBACK_DIM ushr 24) and 0xFF
        assertTrue("blur dim must be lighter", blurAlpha < fallbackAlpha)
    }

    @Test
    fun blurKeepsUniformImageUnchanged() {
        // 纯色图模糊后必须还是同一个颜色，否则整块遮罩会偏色。
        val w = 8
        val h = 8
        val color = 0xFF3366CC.toInt()
        val pixels = IntArray(w * h) { color }
        val out = BitmapBlur.boxBlur(pixels, w, h, BitmapBlur.radiusFor(BitmapBlur.DEFAULT_STRENGTH))
        assertArrayEquals(IntArray(w * h) { color }, out)
    }

    @Test
    fun blurDoesNotMutateInput() {
        // 调用方可能还要复用原数组（例如重试），入参必须保持原样。
        val pixels = IntArray(16) { if (it % 2 == 0) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
        val copy = pixels.copyOf()
        BitmapBlur.boxBlur(pixels, 4, 4, BitmapBlur.radiusFor(BitmapBlur.DEFAULT_STRENGTH))
        assertArrayEquals(copy, pixels)
    }

    @Test
    fun blurSpreadsSharpEdge() {
        // 左黑右白的一条竖边：模糊后中间列必须出现介于两者之间的灰，
        // 否则说明卷积根本没生效（这正是「看着加了模糊其实没糊」的故障形状）。
        val w = 8
        val h = 4
        val pixels =
            IntArray(w * h) { i ->
                val x = i % w
                if (x < w / 2) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            }
        val out = BitmapBlur.boxBlur(pixels, w, h, radius = 1)
        val middle = out[0 * w + (w / 2)]
        val gray = middle and 0xFF
        assertTrue("expected a mid-tone pixel, got $gray", gray in 1..254)
    }

    @Test
    fun blurToleratesSizeMismatch() {
        // 尺寸与数组对不上时不崩、不越界，原样返回副本。
        val pixels = IntArray(10) { 0xFF123456.toInt() }
        val out = BitmapBlur.boxBlur(pixels, 100, 100, BitmapBlur.radiusFor(BitmapBlur.DEFAULT_STRENGTH))
        assertArrayEquals(pixels, out)
    }

    @Test
    fun zeroRadiusIsIdentity() {
        val pixels = IntArray(9) { it }
        assertArrayEquals(pixels, BitmapBlur.boxBlur(pixels, 3, 3, radius = 0))
    }

    @Test
    fun strengthRadiiAreMonotonicAndMatchDefault() {
        // 三档必须越强越糊；默认档必须落在「标准」上，且其半径仍是原先写死的 3。
        assertTrue("radii must increase", BitmapBlur.RADII == BitmapBlur.RADII.sorted())
        assertEquals(3, BitmapBlur.RADII.size)
        assertEquals(3, BitmapBlur.radiusFor(BitmapBlur.DEFAULT_STRENGTH))
        assertEquals(3, BitmapBlur.radiusFor(1))
    }

    @Test
    fun strengthIndexOutOfRangeFallsBackSafely() {
        // 持久化里的档位可能是旧版本遗留的越界值：及时钳住，不抛异常。
        assertEquals(BitmapBlur.radiusFor(0), BitmapBlur.radiusFor(-1))
        assertEquals(BitmapBlur.radiusFor(2), BitmapBlur.radiusFor(99))
    }

    @Test
    fun strongerStrengthBlursMore() {
        // 同一张条纹图：强档应当把边界抹得更平——相邻像素的最大落差比轻档小。
        val w = 16
        val h = 1
        val pixels = IntArray(w) { if (it < w / 2) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }

        fun maxStep(radius: Int): Int {
            val out = BitmapBlur.boxBlur(pixels, w, h, radius)
            var max = 0
            for (i in 1 until w) {
                val d = kotlin.math.abs((out[i] and 0xFF) - (out[i - 1] and 0xFF))
                if (d > max) max = d
            }
            return max
        }
        assertTrue(
            "strong must smooth the edge more, got ${maxStep(BitmapBlur.radiusFor(2))} vs ${maxStep(BitmapBlur.radiusFor(0))}",
            maxStep(BitmapBlur.radiusFor(2)) < maxStep(BitmapBlur.radiusFor(0)),
        )
    }

    @Test
    fun blurMatchesReferenceBoxAverage() {
        // 滑动窗口每趟必须从本趟开始前的快照读窗口：如果边滑边读已被覆盖的 out，
        // 累加和会漂，结果就不再是盒式平均（出亮度条纹）。这里和暴力重算逐像素比对。
        val w = 24
        val h = 24
        val pixels =
            IntArray(w * h) { i ->
                val x = i % w
                val y = i / w
                0xFF000000.toInt() or (((x * 5) and 0xFF) shl 16) or (((y * 7) and 0xFF) shl 8) or ((x + y) * 3 and 0xFF)
            }
        for (radius in listOf(1, 3, 5)) {
            val actual = BitmapBlur.boxBlur(pixels, w, h, radius)
            val expected = referenceBoxBlur(pixels, w, h, radius)
            assertArrayEquals("radius=$radius must match the reference box average", expected, actual)
        }
    }

    /** 每次从冻结副本全量重算的盒式平均，作为滑动窗口版的对照。 */
    private fun referenceBoxBlur(
        pixels: IntArray,
        width: Int,
        height: Int,
        radius: Int,
    ): IntArray {
        var out = pixels.copyOf()
        val span = radius * 2 + 1
        repeat(3) {
            for (horizontal in listOf(true, false)) {
                val src = out.copyOf()
                val limit = if (horizontal) width else height
                val other = if (horizontal) height else width
                for (line in 0 until other) {
                    for (i in 0 until limit) {
                        var a = 0
                        var r = 0
                        var g = 0
                        var b = 0
                        for (j in -radius..radius) {
                            val idx = (i + j).coerceIn(0, limit - 1)
                            val p = if (horizontal) src[line * width + idx] else src[idx * width + line]
                            a += (p ushr 24) and 0xFF
                            r += (p ushr 16) and 0xFF
                            g += (p ushr 8) and 0xFF
                            b += p and 0xFF
                        }
                        val v = ((a / span) shl 24) or ((r / span) shl 16) or ((g / span) shl 8) or (b / span)
                        if (horizontal) out[line * width + i] = v else out[i * width + line] = v
                    }
                }
            }
        }
        return out
    }
}
