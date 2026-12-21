package com.coda.mobileui

import com.coda.palette.SeedPalette

/**
 * 三段弧的几何与配色（纯函数，便于 JVM 单测直接断言）。
 *
 * 三段加起来正好 360°：primaryContainer 180°、secondaryContainer 90°、
 * tertiaryContainer 90°；起点取正上方（-90°）顺时针铺。
 */
internal object PaletteSwatchGeometry {
    const val START_ANGLE = -90f
    const val SWEEP_PRIMARY_CONTAINER = 180f
    const val SWEEP_SECONDARY_CONTAINER = 90f
    const val SWEEP_TERTIARY_CONTAINER = 90f

    /** 外圈底：primary 的 30% 透明度（255 × 0.3 ≈ 77 = 0x4D）。 */
    const val BACKGROUND_ALPHA = 0x4D

    /** 弧线宽度占色块边长的比例。 */
    const val STROKE_RATIO = 0.22f

    /** 弧线外再留的边距占边长的比例（让 30% 的主色底露出来）。 */
    const val RING_INSET_RATIO = 0.04f

    /** 一段弧：起始角、扫过的角度、颜色。 */
    data class Arc(
        val start: Float,
        val sweep: Float,
        val color: Int,
    )

    fun arcs(palette: SeedPalette): List<Arc> =
        listOf(
            Arc(START_ANGLE, SWEEP_PRIMARY_CONTAINER, palette.primaryContainer),
            Arc(
                START_ANGLE + SWEEP_PRIMARY_CONTAINER,
                SWEEP_SECONDARY_CONTAINER,
                palette.secondaryContainer,
            ),
            Arc(
                START_ANGLE + SWEEP_PRIMARY_CONTAINER + SWEEP_SECONDARY_CONTAINER,
                SWEEP_TERTIARY_CONTAINER,
                palette.tertiaryContainer,
            ),
        )

    /** 外圈底的颜色：保留 primary 的 RGB，alpha 固定 30%。 */
    fun background(palette: SeedPalette): Int = (palette.primary and 0x00FFFFFF) or (BACKGROUND_ALPHA shl 24)
}
