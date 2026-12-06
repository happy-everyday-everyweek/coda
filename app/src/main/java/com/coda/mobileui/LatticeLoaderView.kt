package com.coda.mobileui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.Choreographer
import android.view.View

/**
 * Lattice 点阵脉冲指示器：3x3 网格按 orbit 图案（外圈顺时针、中心为洞）级联点亮。
 * 动画参数复刻 react-bits 的 LatticeLoader：单格错相 108ms、全程 864ms，
 * 关键帧 0/100% 为 idle、18/42% 为峰值、62% 回到 idle，缓动 cubic-bezier(0.77, 0, 0.175, 1)。
 */
class LatticeLoaderView
    @JvmOverloads
    constructor(
        context: Context,
        attrs: AttributeSet? = null,
    ) : View(context, attrs) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        // orbit 图案：按行主序的每格序号，-1 为洞（不参与动画）。
        private val cells = intArrayOf(0, 1, 2, 7, -1, 3, 6, 5, 4)
        private val dMs = 90f * 1.2f
        private val cycleMs = 8f * dMs
        private val idle = 0.15f

        private val density = resources.displayMetrics.density
        private val cellPx = 6f * density
        private val gapPx = 2f * density
        private val radiusPx = (cellPx * 0.25f).coerceAtLeast(1f)
        private val rect = RectF()

        private var color = 0xFF888888.toInt()
        private var offsetMs = 0L
        private var startAt = 0L
        private var animating = false

        // 帧回调是否已投递：start() 投递时置位、doFrame 顶部复位。onTick 里
        // stop+start 成对时 start 已重新投递，doFrame 若只看 animating 会再挂
        // 一份，同一帧排两份回调、每帧跑两次——必须靠它区分这两种状态。
        private var frameScheduled = false

        // 生命周期（不可见/离窗）主动暂停时置位：恢复可见只续播这类暂停，
        // 显式 stop() 与从未 start() 的视图保持静止（!animating 无法区分二者）。
        private var pausedByLifecycle = false
        private var lastTickDs = -1L

        /** 每 0.1 秒回调一次已用时长（毫秒）。 */
        var onTick: ((Long) -> Unit)? = null

        fun setIndicatorColor(c: Int) {
            color = c
            invalidate()
        }

        /** 开始动画；offset 为已流逝时长，用于重建视图后恢复相位与计时。 */
        fun start(offset: Long) {
            offsetMs = offset
            startAt = SystemClock.uptimeMillis()
            if (!animating) {
                animating = true
                frameScheduled = true
                Choreographer.getInstance().postFrameCallback(frameCallback)
            }
        }

        fun stop() {
            if (!animating) return
            animating = false
            // 冻结当前相位并清零起点：stop 后的绘制回到静止帧而不是随机中间帧。
            offsetMs = elapsed()
            startAt = 0L
            Choreographer.getInstance().removeFrameCallback(frameCallback)
        }

        // 未 start（或已 stop）时返回已恢复的 offset 相位：startAt=0 时直接相减
        // 会得到以百万毫秒计的巨大值，把静止视图画成脉冲动画的随机中间帧。
        private fun elapsed(): Long =
            if (startAt == 0L) offsetMs else offsetMs + (SystemClock.uptimeMillis() - startAt)

        private val frameCallback =
            object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    if (!animating) return
                    frameScheduled = false
                    invalidate()
                    val t = elapsed()
                    val ds = t / 100
                    if (ds != lastTickDs) {
                        lastTickDs = ds
                        onTick?.invoke(t)
                    }
                    // onTick 里可能触发 stop()（或 stop+start 成对）：无条件重挂会让回调
                    // 在停止后复活；stop+start 时 start 已重新投递（frameScheduled 已
                    // 置位），这里再挂会同一帧排队两份、每帧跑两次。必须双守卫。
                    if (animating && !frameScheduled) {
                        frameScheduled = true
                        Choreographer.getInstance().postFrameCallback(this)
                    }
                }
            }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            stop()
        }

        // 自身/祖先 GONE 或 INVISIBLE 时停帧循环：纯装饰动画没人看得见还在
        // 每帧 invalidate 是白耗 CPU。只续播生命周期自己暂停的动画：显式
        // stop() 与从未 start() 的视图回 VISIBLE 时保持静止，不被暗中复活。
        override fun onVisibilityChanged(
            changedView: View,
            visibility: Int,
        ) {
            super.onVisibilityChanged(changedView, visibility)
            if (visibility != VISIBLE) {
                pausedByLifecycle = animating
                stop()
            } else if (pausedByLifecycle && isAttachedToWindow) {
                pausedByLifecycle = false
                start(offsetMs)
            }
        }

        // 窗口整体不可见（熄屏、activity 退后台但视图仍持有）同样暂停；
        // 恢复续播的条件与 onVisibilityChanged 一致，只限生命周期自己暂停的。
        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(visibility)
            if (visibility != VISIBLE) {
                pausedByLifecycle = animating
                stop()
            } else if (pausedByLifecycle && isAttachedToWindow) {
                pausedByLifecycle = false
                start(offsetMs)
            }
        }

        override fun onMeasure(
            widthMeasureSpec: Int,
            heightMeasureSpec: Int,
        ) {
            val side = (3 * cellPx + 2 * gapPx).toInt()
            setMeasuredDimension(
                resolveSize(side + paddingLeft + paddingRight, widthMeasureSpec),
                resolveSize(side + paddingTop + paddingBottom, heightMeasureSpec),
            )
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            // Long 域传参：Float 在 >2^24ms 后 ms 级量化，长驻 loader 的脉冲会抖。
            val t = elapsed()
            val ox = paddingLeft.toFloat()
            val oy = paddingTop.toFloat()
            var idx = 0
            for (row in 0 until 3) {
                for (col in 0 until 3) {
                    val unit = cells[idx]
                    idx++
                    val alpha = if (unit < 0) idle * 0.47f else cellAlpha(t, unit)
                    if (alpha <= 0.004f) continue
                    paint.color = color
                    paint.alpha = (alpha * 255f + 0.5f).toInt().coerceIn(0, 255)
                    val left = ox + col * (cellPx + gapPx)
                    val top = oy + row * (cellPx + gapPx)
                    rect.set(left, top, left + cellPx, top + cellPx)
                    canvas.drawRoundRect(rect, radiusPx, radiusPx, paint)
                }
            }
        }

        private fun cellAlpha(
            t: Long,
            unit: Int,
        ): Float {
            // 相位全程留在 Long 域：Float 只有 24 位尾数，运行超过 ~4.6h 后
            // ms 级量化（一天后 ≈16ms）会占掉 864ms 周期的一大截，长时
            // 常驻的脉冲会肉眼可见地抖动。回卷后再转 Float。
            val ti = t - unit * dMs.toLong()
            if (ti < 0L) return idle
            return pulse((ti % cycleMs.toLong()).toFloat() / cycleMs)
        }

        /** 关键帧 0/100% idle、18/42% peak、62% idle。 */
        private fun pulse(p: Float): Float =
            when {
                p < 0.18f -> idle + (1f - idle) * ease(p / 0.18f)
                p < 0.42f -> 1f
                p < 0.62f -> 1f - (1f - idle) * ease((p - 0.42f) / 0.2f)
                else -> idle
            }

        /** cubic-bezier(0.77, 0, 0.175, 1)：给定进度 x 返回对应插值。 */
        private fun ease(x: Float): Float {
            var lo = 0f
            var hi = 1f
            var t = x
            repeat(16) {
                t = (lo + hi) / 2f
                if (bezX(t) < x) lo = t else hi = t
            }
            return bezY(t)
        }

        private fun bezX(t: Float): Float {
            val u = 1f - t
            return 3f * u * u * t * 0.77f + 3f * u * t * t * 0.175f + t * t * t
        }

        private fun bezY(t: Float): Float {
            val u = 1f - t
            return 3f * u * t * t + t * t * t
        }
    }
