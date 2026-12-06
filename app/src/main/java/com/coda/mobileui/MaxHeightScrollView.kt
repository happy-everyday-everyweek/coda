package com.coda.mobileui

import android.content.Context
import android.util.AttributeSet
import android.widget.ScrollView

/**
 * 限高滚动容器：内容少时高度随内容，内容多时不超过上限并内部滚动。
 *
 * 模型选择卡片挂在 wrap_content 的卡片里，直接放 ScrollView 会一直撑高，
 * 列表略长就超出屏幕；这里在测量阶段截断，保证多模型时可滚动查看。
 */
class MaxHeightScrollView
    @JvmOverloads
    constructor(
        context: Context,
        attrs: AttributeSet? = null,
        defStyleAttr: Int = 0,
    ) : ScrollView(context, attrs, defStyleAttr) {
        /** 高度上限（像素），0 表示不限制；改值即触发重新测量，运行期调整立即生效。 */
        var maxHeightPx: Int = 0
            set(value) {
                if (field != value) {
                    field = value
                    requestLayout()
                }
            }

        override fun onMeasure(
            widthMeasureSpec: Int,
            heightMeasureSpec: Int,
        ) {
            // 上限必须与父容器约束取小：父给 EXACTLY 就原样沿用精确值，
            // 否则用 AT_MOST 套上限，别越过父容器的尺寸契约。
            val spec =
                if (maxHeightPx > 0) {
                    val parentSize = MeasureSpec.getSize(heightMeasureSpec)
                    // UNSPECIFIED 下 size 没有意义（父容器常传 0）：不能拿它取小，
                    // 否则 bound=0、视图被压成零高（OCR #975）。此时只受自身上限约束。
                    val bound =
                        if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) {
                            maxHeightPx
                        } else {
                            minOf(parentSize, maxHeightPx)
                        }
                    val mode =
                        if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
                            MeasureSpec.EXACTLY
                        } else {
                            MeasureSpec.AT_MOST
                        }
                    MeasureSpec.makeMeasureSpec(bound, mode)
                } else {
                    heightMeasureSpec
                }
            super.onMeasure(widthMeasureSpec, spec)
        }
    }
