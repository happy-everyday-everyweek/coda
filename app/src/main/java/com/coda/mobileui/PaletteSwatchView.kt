package com.coda.mobileui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.coda.palette.PaletteStyle
import com.coda.palette.SeedPalette

/**
 * 三段弧色块预览：外圈是 primary 30% 透明的圆角底，里面用三段弧画出
 * primaryContainer（180°）/ secondaryContainer（90°）/ tertiaryContainer（90°）。
 *
 * 为什么不是纯色圆点：用户选的是**种子色**，真正决定观感的是整套色板；
 * 纯色圆点看不出这套色板长什么样，也看不出不同配色风格的差别。三段弧把
 * 「容器色 + 主色底」直接画出来，切风格时色块本身就会明显变化。
 *
 * 色板在后台线程算（[PaletteState.request]），算完 `postInvalidate` 重绘；
 * 结果按「种子 × 风格 × 明暗」缓存，同一个色块反复出现不会重复计算。
 */
class PaletteSwatchView
    @JvmOverloads
    constructor(
        context: Context,
        attrs: AttributeSet? = null,
        defStyleAttr: Int = 0,
    ) : View(context, attrs, defStyleAttr) {
        private var palette: SeedPalette? = null
        private var pendingKey: PaletteState.Key? = null

        private val fillPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
            }

        private val arcPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.BUTT
            }

        private val bounds = RectF()

        /**
         * 指定要预览的种子色与风格。明暗跟随这个 View 的当前配置
         * （与 [PaletteColors] 同一口径，切深浅色后会随页面重建重新取色）。
         */
        fun setSeed(
            seed: Int,
            style: PaletteStyle,
        ) {
            val key = PaletteState.Key(seed, style, isDarkConfiguration())
            if (key == pendingKey) return
            pendingKey = key
            val ready = PaletteState.paletteFor(key)
            if (ready != null) {
                palette = ready
                invalidate()
                return
            }
            palette = null
            invalidate()
            PaletteState.request(key) { computed ->
                // 回调在后台线程；postInvalidate 是线程安全的。
                post {
                    if (pendingKey == key) {
                        palette = computed
                        invalidate()
                    }
                }
            }
        }

        private fun isDarkConfiguration(): Boolean =
            (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES

        override fun onDraw(canvas: Canvas) {
            val p = palette ?: return
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val size = minOf(w, h)
            val left = (w - size) / 2f
            val top = (h - size) / 2f

            // 外圈：primary 30% 透明度的圆角底（圆角取半径，即圆形）。
            fillPaint.color = PaletteSwatchGeometry.background(p)
            bounds.set(left, top, left + size, top + size)
            val radius = size / 2f
            canvas.drawRoundRect(bounds, radius, radius, fillPaint)

            // 三段弧：留出一圈内边距，弧宽取色块边长的 22%。
            val stroke = size * STROKE_RATIO
            arcPaint.strokeWidth = stroke
            val inset = stroke / 2f + size * RING_INSET_RATIO
            bounds.set(left + inset, top + inset, left + size - inset, top + size - inset)
            PaletteSwatchGeometry.arcs(p).forEach { arc ->
                arcPaint.color = arc.color
                canvas.drawArc(bounds, arc.start, arc.sweep, false, arcPaint)
            }
        }

        companion object {
            /** 弧线宽度占色块边长的比例。 */
            const val STROKE_RATIO = 0.22f

            /** 弧线外再留的边距占边长的比例（让 30% 的主色底露出来）。 */
            const val RING_INSET_RATIO = 0.04f
        }
    }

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
