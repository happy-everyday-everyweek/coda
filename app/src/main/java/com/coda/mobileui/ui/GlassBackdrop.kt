package com.coda.mobileui.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import com.coda.mobileui.SettingsStore
import com.coda.mobileui.core.AppLog
import com.coda.mobileui.core.Bg

/**
 * 顶栏 / 底部工具栏的模糊 + 玻璃拟态（#1105）。
 *
 * 两个能力分开控制，各自一个开关（见 `SettingsStore`）：
 * - **模糊**（blur）：把 [source]（内容区）里对应 [host] 的那一块截图 → 降采样 → 后台盒式模糊 → 贴回 [host] 最底层；
 * - **玻璃**（glass）：半透明表面色 + 描边 + 顶部高光。
 *
 * 滚动时刷新模糊底图（由 `MainActivity` 节流）。它不每帧截：每次只截 [host] 那一条，
 * 画在降采样尺寸的画布上，后台只算几十×几十的像素矩阵。
 *
 * 兜底：任何一步失败都保留 [fallback] 表面色；关闭模糊时不显示底图，画面就是普通表面。
 */
class GlassBackdrop(
    private val host: View,
    private val source: View,
    /** 本位置的模糊开关（读 SettingsStore）。 */
    private val blurEnabled: (SettingsStore) -> Boolean,
    /** 本位置的玻璃开关（读 SettingsStore）。 */
    private val glassEnabled: (SettingsStore) -> Boolean,
    /** 玻璃/模糊上的表面色（半透明）。 */
    private val tint: Int,
    /** 底图还没算出来 / 失败 / 关闭模糊时的兜底色（不透明）。 */
    private val fallback: Int,
) {
    /** 模糊底图层：最底层，宿主其余子 View（按钮、卡片）盖在它上面。 */
    private val blurImage: ImageView =
        ImageView(host.context).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            background = ColorDrawable(fallback)
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

    /** 玻璃覆盖层：半透明表面色 + 描边（底部一条线）+ 顶部高光。 */
    private val glassOverlay: View =
        View(host.context).apply {
            background = glassDrawable()
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

    private var generation = 0
    private var attached = false

    /** 每帧刷新时记住上次的兜底色，避免每次滚动都新建一个 ColorDrawable。 */
    private var lastBackground: Int? = null

    /** 已释放：后台结果回来时发现宿主已不在，直接回收位图而不是泄漏。 */
    private var released = false

    private fun glassDrawable(): Drawable {
        // 玻璃 = 半透明表面色 + 描边 + 顶部高光（三层叠起来）。
        val tintLayer =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(tint)
                setStroke(strokePx(), strokeColor())
            }
        // 顶部高光：一条很淡的白色渐变，让边缘有玻璃反光感。
        val highlight =
            GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.argb(26, 255, 255, 255), Color.argb(0, 255, 255, 255)),
            ).apply {
                shape = GradientDrawable.RECTANGLE
            }
        return android.graphics.drawable.LayerDrawable(arrayOf(tintLayer, highlight))
    }

    private fun strokePx(): Int = (1f * host.resources.displayMetrics.density).toInt().coerceAtLeast(1)

    private fun strokeColor(): Int = Color.argb((0.28f * 255).toInt(), Color.red(fallback), Color.green(fallback), Color.blue(fallback))

    fun attach() {
        if (attached) return
        val parent = host as? FrameLayout
        if (parent == null) {
            AppLog.e(TAG, "GlassBackdrop 的 host 必须是 FrameLayout，模糊/玻璃不会生效")
            return
        }
        // 模糊底图放在最底层（index 0）；玻璃覆盖层只比它高一层（index 1），
        // 保证宿主的按钮/卡片仍在两层之上。
        //
        // 层要盖住整个 host——包括它的 padding 区（top_bar 的 paddingTop 是状态栏
        // 高度、左右 4dp）。直接 MATCH_PARENT 会被布局进 padding 里，状态栏那条和
        // 两侧就露出未模糊的内容，出现接缝。用负 margin 撑出 padding 区，并关掉
        // host 的 clipToPadding，层才真的铺满。
        parent.clipToPadding = false
        parent.clipChildren = false
        val lp =
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )

        lp.leftMargin = -host.paddingLeft
        lp.topMargin = -host.paddingTop
        lp.rightMargin = -host.paddingRight
        lp.bottomMargin = -host.paddingBottom
        parent.addView(blurImage, 0, lp)
        parent.addView(glassOverlay, 1, FrameLayout.LayoutParams(lp))
        attached = true
    }

    /** 重新拍一张并刷新模糊底图；调用方负责节流。 */
    fun refresh() {
        if (!attached || released) return
        val store = SettingsStore.get(host.context)
        // 玻璃开关只影响覆盖层；模糊开关只影响底图——两者互不依赖。
        val glassOn = glassEnabled(store)
        val blurOn = blurEnabled(store)
        glassOverlay.visibility = if (glassOn) View.VISIBLE else View.GONE
        // 底图的兜底色：开模糊时先用表面色垫着（底图到了会盖掉），
        // 只开玻璃（半透明）时用透明，才能透出背后的内容；两者都关时回到原来的不透明表面。
        val background = if (!blurOn && glassOn) Color.TRANSPARENT else fallback
        if (background != lastBackground) {
            lastBackground = background
            blurImage.background = ColorDrawable(background)
        }
        if (!blurOn) {
            clear()
            return
        }
        val hostW = host.width
        val hostH = host.height
        if (hostW <= 0 || hostH <= 0) return
        val srcW = source.width
        val srcH = source.height
        if (srcW <= 0 || srcH <= 0) return

        // host 在 source 里的位置（两者可能不是父子，所以用窗口坐标换算）。
        val hostLoc = IntArray(2)
        val srcLoc = IntArray(2)
        host.getLocationInWindow(hostLoc)
        source.getLocationInWindow(srcLoc)
        val offsetX = hostLoc[0] - srcLoc[0]
        val offsetY = hostLoc[1] - srcLoc[1]
        if (offsetY >= srcH || offsetY + hostH <= 0 || offsetX >= srcW || offsetX + hostW <= 0) {
            // host 完全不在 source 范围内（纵向或横向）：清空底图，露出兜底色。
            clear()
            return
        }

        val size = BitmapBlur.downsampleSize(hostW, hostH) ?: return
        val gen = ++generation
        val radius = BitmapBlur.radiusFor(store.blurStrengthIndex)

        // 只截 host 那一条：画在降采样尺寸的画布上，平移让 host 区域对齐画布左上角。
        // 亲手管理 snapshot 的生命周期：draw 抛异常时也要把它回收掉，不能泄漏。
        var snapshot: Bitmap? = null
        val pixels =
            try {
                val bmp = Bitmap.createBitmap(size.first, size.second, Bitmap.Config.ARGB_8888)
                snapshot = bmp
                val canvas = Canvas(bmp)
                canvas.scale(
                    size.first / hostW.toFloat(),
                    size.second / hostH.toFloat(),
                )
                canvas.translate(-offsetX.toFloat(), -offsetY.toFloat())
                source.draw(canvas)
                IntArray(bmp.width * bmp.height).also {
                    bmp.getPixels(it, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                }
            } catch (t: Throwable) {
                AppLog.e(TAG, "玻璃底图截图失败", t)
                null
            } finally {
                snapshot?.recycle()
            } ?: return

        Bg.run {
            val blurred =
                runCatching {
                    BitmapBlur.boxBlur(pixels, size.first, size.second, radius)
                }.getOrNull() ?: return@run
            val result =
                runCatching {
                    Bitmap.createBitmap(blurred, size.first, size.second, Bitmap.Config.ARGB_8888)
                }.getOrNull() ?: return@run
            host.post {
                // 宿主已销毁 / 已释放 / 结果过期：位图不会有人接管，必须当场回收。
                if (released || gen != generation || !host.isAttachedToWindow) {
                    result.recycle()
                    return@post
                }
                clearBitmap()
                blurImage.setImageBitmap(result)
            }
        }
    }

    /** 清掉底图，露出兜底色。 */
    fun clear() {
        generation++
        clearBitmap()
    }

    /** 宿主销毁时调用：丢弃在途结果并回收持有的位图。 */
    fun release() {
        released = true
        generation++
        clearBitmap()
    }

    private fun clearBitmap() {
        val old = (blurImage.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
        blurImage.setImageDrawable(null)
        if (old != null && !old.isRecycled) old.recycle()
    }

    companion object {
        private const val TAG = "GlassBackdrop"

        /** 玻璃上的半透明表面色：用 `?attr/colorSurface` 叠 0.72 alpha。 */
        fun tintOf(view: View): Int {
            val surface =
                com.google.android.material.color.MaterialColors.getColor(
                    view,
                    com.google.android.material.R.attr.colorSurface,
                    Color.WHITE,
                )
            return Color.argb((0.72f * 255).toInt(), Color.red(surface), Color.green(surface), Color.blue(surface))
        }
    }
}
