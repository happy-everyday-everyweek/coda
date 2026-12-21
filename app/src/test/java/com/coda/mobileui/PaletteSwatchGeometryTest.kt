package com.coda.mobileui

import com.coda.palette.PaletteStyle
import com.coda.palette.SeedPaletteGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 三段弧色块预览的几何与配色。
 *
 * 参考实现是「180° + 90° + 90°」三段弧分别画 primaryContainer / secondaryContainer /
 * tertiaryContainer，外圈是 primary 30% 透明的圆角底。这里把角度、顺序、透明度都钉住：
 * 角度之和不是 360° 会露出一段空白，顺序错了色块就不是那套色板的样子。
 */
class PaletteSwatchGeometryTest {
    private val palette =
        SeedPaletteGenerator.generate(0xFF3A7BD5.toInt(), PaletteStyle.TONAL_SPOT, isDark = false)

    @Test
    fun threeArcsCoverTheFullCircle() {
        val arcs = PaletteSwatchGeometry.arcs(palette)
        assertEquals(3, arcs.size)
        assertEquals(180f, arcs[0].sweep, 0.001f)
        assertEquals(90f, arcs[1].sweep, 0.001f)
        assertEquals(90f, arcs[2].sweep, 0.001f)
        assertEquals(360f, arcs.sumOf { it.sweep.toDouble() }.toFloat(), 0.001f)
    }

    @Test
    fun arcsStartAtTopAndAreContiguous() {
        val arcs = PaletteSwatchGeometry.arcs(palette)
        assertEquals(-90f, arcs[0].start, 0.001f)
        // 每段从上一段结束处接着画，中间不留缝。
        assertEquals(arcs[0].start + arcs[0].sweep, arcs[1].start, 0.001f)
        assertEquals(arcs[1].start + arcs[1].sweep, arcs[2].start, 0.001f)
    }

    @Test
    fun arcsUseTheThreeContainerColors() {
        val arcs = PaletteSwatchGeometry.arcs(palette)
        assertEquals(palette.primaryContainer, arcs[0].color)
        assertEquals(palette.secondaryContainer, arcs[1].color)
        assertEquals(palette.tertiaryContainer, arcs[2].color)
        // 三个容器色互不相同，色块才能看出层次。
        assertTrue(arcs.map { it.color }.distinct().size == 3)
    }

    @Test
    fun backgroundIsPrimaryAtThirtyPercentAlpha() {
        val bg = PaletteSwatchGeometry.background(palette)
        assertEquals(0x4D, (bg ushr 24) and 0xFF)
        assertEquals(palette.primary and 0x00FFFFFF, bg and 0x00FFFFFF)
    }

    @Test
    fun arcsChangeWithStyleForTheSameSeed() {
        val vibrant =
            SeedPaletteGenerator.generate(0xFF3A7BD5.toInt(), PaletteStyle.VIBRANT, isDark = false)
        val a = PaletteSwatchGeometry.arcs(palette).map { it.color }
        val b = PaletteSwatchGeometry.arcs(vibrant).map { it.color }
        // 「切换配色风格后同一 seed 产生明显不同的色板」——色块预览也要能看出差异。
        assertTrue(a != b)
    }
}
