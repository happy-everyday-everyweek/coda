package com.coda.mobileui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.Bundle
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import com.google.android.material.color.MaterialColors
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * 模型强度滑杆，5 档：轻度 / 中 / 高 / 极高 / Max。
 *
 * 轨道左端到滑块为渐变填充（深主色 -> 主色），中间 5 个刻度点，滑块是白色圆；
 * 到 Max 档时滑块周围扩散粒子。颜色全部取自主题，深色模式与自定义主色都会跟着变。
 */
class StrengthSliderView
    @JvmOverloads
    constructor(
        context: Context,
        attrs: AttributeSet? = null,
        defStyleAttr: Int = 0,
    ) : View(context, attrs, defStyleAttr) {
        var level: Int = 0
            private set

        var onLevelChanged: ((Int) -> Unit)? = null

        private val density = resources.displayMetrics.density

        private fun dp(v: Float) = v * density

        private val knobRadius = dp(18f)
        private val trackHeight = dp(30f)

        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val knobPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                // 不再写死白色：浅色模式的轨道是浅灰，白滑块对比度接近 1:1，看不见当前档位。
                color =
                    MaterialColors.getColor(
                        this@StrengthSliderView,
                        androidx.appcompat.R.attr.colorPrimary,
                        Color.WHITE,
                    )
            }
        private val knobShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x1A000000 }
        private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val starPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        /** 轨道填充渐变：只在尺寸变化时重建，避免每帧 new。 */
        private var fillShader: LinearGradient? = null

        /** onDraw 复用的矩形，用 set() 改尺寸，避免每帧分配。 */
        private val rect = RectF()

        /** 星点整体透明度：只在 Max 档显示。 */
        private var starsAlpha = 0f
        private var starsAnimator: ValueAnimator? = null

        /** 轨道上缓慢闪烁的星点。 */
        private class Star(
            val x: Float,
            val y: Float,
            val radius: Float,
            val phase: Float,
            val speed: Float,
        )

        private val stars = mutableListOf<Star>()
        private var starAnimator: ValueAnimator? = null
        private var clock = 0f

        private val trackColor =
            MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorSurfaceContainerHighest,
                Color.LTGRAY,
            )
        private val primaryColor =
            MaterialColors.getColor(
                this,
                androidx.appcompat.R.attr.colorPrimary,
                Color.BLACK,
            )
        private val fillStart = blend(primaryColor, trackColor, 0.45f)

        private var fraction = 0f
        private var levelAnimator: ValueAnimator? = null
        private var particleAnimator: ValueAnimator? = null
        private val particles = mutableListOf<Particle>()

        private class Particle(
            var x: Float,
            var y: Float,
            val dx: Float,
            val dy: Float,
            var life: Float,
            val radius: Float,
            val square: Boolean,
        )

        override fun onSizeChanged(
            w: Int,
            h: Int,
            oldw: Int,
            oldh: Int,
        ) {
            super.onSizeChanged(w, h, oldw, oldh)
            // 旋转/尺寸变化后按新尺寸重建，否则星点会画到新轨道外面或挤在某一端。
            if (w > 0 && h > 0 && (stars.isEmpty() || w != oldw || h != oldh)) {
                stars.clear()
                buildStars(w, h)
            }
            // 填充渐变依赖宽度，尺寸变化时一并重建；w == 0 时留到下次。
            if (w > 0) {
                fillShader =
                    LinearGradient(
                        knobRadius,
                        0f,
                        w - knobRadius,
                        0f,
                        fillStart,
                        primaryColor,
                        Shader.TileMode.CLAMP,
                    )
            }
        }

        /** 沿轨道铺一层星点，动画里缓慢闪烁。 */
        private fun buildStars(
            w: Int,
            h: Int,
        ) {
            val left = knobRadius
            val right = w - knobRadius
            val centerY = h / 2f
            val random = Random(7)
            repeat(38) {
                stars +=
                    Star(
                        left + random.nextFloat() * (right - left),
                        centerY + (random.nextFloat() - 0.5f) * trackHeight * 0.72f,
                        dp(0.8f) + random.nextFloat() * dp(1.7f),
                        random.nextFloat() * 6.2832f,
                        0.5f + random.nextFloat() * 1.1f,
                    )
            }
            ensureStarAnimator()
        }

        /** 只在附着窗口时跑星点动画：脱离后必须停，否则每开一次面板就多一个常驻动画。 */
        private fun ensureStarAnimator() {
            // 只在附着窗口时跑，脱离后不能再拉起常驻循环。
            if (!isAttachedToWindow) return
            // 非 Max 档且星点已完全淡出时没有任何可画内容，别空转整屏重绘。
            if (starsAlpha <= 0f && level != LEVELS.size - 1) return
            if (starAnimator?.isRunning == true) return
            starAnimator =
                ValueAnimator.ofFloat(0f, 1f).apply {
                    // 循环动画不入 Motion 三档：三档是给一次性过渡用的，
                    // 星点/粒子这类常驻循环压到 340ms 会快得刺眼。
                    duration = STAR_LOOP_MS
                    repeatCount = ValueAnimator.INFINITE
                    addUpdateListener {
                        clock += 0.055f
                        invalidate()
                    }
                    start()
                }
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (stars.isNotEmpty()) ensureStarAnimator()
        }

        override fun onDetachedFromWindow() {
            starAnimator?.cancel()
            starAnimator = null
            starsAnimator?.cancel()
            starsAnimator = null
            // 若在淡入淡出中途脱离，把透明度定到目标档位，重挂载后状态一致。
            starsAlpha = if (level == LEVELS.size - 1) 1f else 0f
            levelAnimator?.cancel()
            levelAnimator = null
            particleAnimator?.cancel()
            particleAnimator = null
            super.onDetachedFromWindow()
        }

        init {
            isClickable = true
            contentDescription = "模型强度，${LEVELS[level]}"
        }

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.className = StrengthSliderView::class.java.name
            // 把当前档位作为范围信息暴露给 TalkBack（RangeInfo 自 API 19 起可用）。
            info.rangeInfo =
                AccessibilityNodeInfo.RangeInfo(
                    AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT,
                    0f,
                    (LEVELS.size - 1).toFloat(),
                    level.toFloat(),
                )
            info.isScrollable = true
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        }

        override fun performAccessibilityAction(
            action: Int,
            arguments: Bundle?,
        ): Boolean =
            when (action) {
                // 无障碍上/下滚动切换档位，走 setLevel 保证粒子/星点/回调一致。
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> {
                    setLevel((level + 1).coerceAtMost(LEVELS.size - 1))
                    true
                }

                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> {
                    setLevel((level - 1).coerceAtLeast(0))
                    true
                }

                else -> {
                    super.performAccessibilityAction(action, arguments)
                }
            }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (width == 0) return

            val centerY = height / 2f
            val left = knobRadius
            val right = width - knobRadius
            val radius = trackHeight / 2f

            trackPaint.color = trackColor
            rect.set(left, centerY - radius, right, centerY + radius)
            canvas.drawRoundRect(rect, radius, radius, trackPaint)

            val knobX = left + (right - left) * fraction
            if (knobX > left + 1f) {
                // 复用 onSizeChanged 里建好的渐变；极少数未走 onSizeChanged 的情况再兜底建一次。
                fillPaint.shader =
                    fillShader ?: LinearGradient(
                        left,
                        0f,
                        right,
                        0f,
                        fillStart,
                        primaryColor,
                        Shader.TileMode.CLAMP,
                    ).also { fillShader = it }
                rect.set(left, centerY - radius, knobX, centerY + radius)
                canvas.drawRoundRect(rect, radius, radius, fillPaint)
                fillPaint.shader = null
            }

            val steps = LEVELS.size - 1
            val dotInset = dp(12f)
            val dotStart = left + dotInset
            val dotSpan = (right - left) - dotInset * 2
            for (i in 0..steps) {
                val x = dotStart + dotSpan * i / steps
                dotPaint.color = if (x <= knobX) 0x66FFFFFF else 0x33000000
                canvas.drawCircle(x, centerY, dp(2.6f), dotPaint)
            }

            // 轨道上的星点：只有 Max 档才出现，颜色跟随主题（主色的浅调）
            if (starsAlpha > 0.01f) {
                stars.forEach { s ->
                    val alpha =
                        (0.28f + 0.5f * (0.5f + 0.5f * sin(clock * s.speed + s.phase)))
                            .coerceIn(0f, 1f) * starsAlpha
                    starPaint.color =
                        Color.argb(
                            (alpha * 255).toInt().coerceIn(0, 255),
                            Color.red(primaryColor),
                            Color.green(primaryColor),
                            Color.blue(primaryColor),
                        )
                    canvas.drawCircle(s.x, s.y, s.radius, starPaint)
                }
            }

            canvas.drawCircle(knobX, centerY + dp(2f), knobRadius, knobShadowPaint)
            canvas.drawCircle(knobX, centerY, knobRadius, knobPaint)

            if (particles.isNotEmpty()) {
                particles.forEach { p ->
                    val alpha = (p.life * 150).toInt().coerceIn(0, 255)
                    particlePaint.color =
                        if (p.life > 0.72f) {
                            Color.argb(alpha, 255, 255, 255)
                        } else {
                            Color.argb(
                                alpha,
                                Color.red(primaryColor),
                                Color.green(primaryColor),
                                Color.blue(primaryColor),
                            )
                        }
                    if (p.square) {
                        canvas.drawRect(
                            p.x - p.radius,
                            p.y - p.radius,
                            p.x + p.radius,
                            p.y + p.radius,
                            particlePaint,
                        )
                    } else {
                        canvas.drawCircle(p.x, p.y, p.radius, particlePaint)
                    }
                }
            }
        }

        // 手势起点与起始档位（OCR #820）：横向过 slop 才锁父容器，
        // CANCEL 回滚到按下时的档位——拖到一半被抢走不能把未确认值持久化。
        private var dragDownX = 0f
        private var dragDownY = 0f
        private var dragStartLevel = 0
        private var dragLocked = false

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (width == 0) return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // 只记录起点，等过了 slop 锁定手势或 UP 时才真正改档，
                    // 否则从滑杆起步的纵向滚动/普通点击都会先改一次值。
                    dragDownX = event.x
                    dragDownY = event.y
                    dragStartLevel = level
                    dragLocked = false
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = kotlin.math.abs(event.x - dragDownX)
                    val dy = kotlin.math.abs(event.y - dragDownY)
                    // 标准滑杆行为：横向位移过 touchSlop 且压过纵向才禁拦截。
                    // DOWN 就无条件锁会让从滑杆起步的纵向滚动/下拉全部失效。
                    if (!dragLocked && dx > android.view.ViewConfiguration.get(context).scaledTouchSlop && dx > dy) {
                        dragLocked = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (dragLocked) applyDrag(event.x)
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    // 没锁定手势说明是点击：在抬起处定位（tap-to-seek）。
                    if (!dragLocked) applyDrag(event.x)
                    setLevel(level, animate = true)
                    performClick()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    // 取消不是确认：回滚到按下时的档位（OCR #820）。
                    // MOVE 阶段 setLevel 已把中间值报给监听器并持久化，
                    // 不回滚的话被父容器抢走的手势会留下未确认的档位。
                    parent?.requestDisallowInterceptTouchEvent(false)
                    setLevel(dragStartLevel, animate = true)
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        private fun applyDrag(x: Float) {
            val left = knobRadius
            val right = width - knobRadius
            val raw = ((x - left) / (right - left)).coerceIn(0f, 1f)
            val snapped = Math.round(raw * (LEVELS.size - 1))
            // 拖动中 fraction 始终跟随手指，只有对外报告的 level 吸附到刻度；
            // 否则每越过一个刻度滑块就跳一下再被 MOVE 拉回，来回抖动。
            levelAnimator?.cancel()
            levelAnimator = null
            fraction = raw
            if (snapped != level) {
                level = snapped
                contentDescription = "模型强度，${LEVELS[snapped]}"
                onLevelChanged?.invoke(snapped)
                setStarsVisible(snapped == LEVELS.size - 1)
                if (snapped == LEVELS.size - 1) spawnParticles() else particles.clear()
            }
            invalidate()
        }


        /** 切换档位；animate 为 true 时滑块弹到目标刻度。 */
        fun setLevel(
            value: Int,
            animate: Boolean = true,
        ) {
            val target = value.coerceIn(0, LEVELS.size - 1)
            val to = target / (LEVELS.size - 1f)
            val changed = target != level
            level = target

            levelAnimator?.cancel()
            if (animate) {
                levelAnimator =
                    ValueAnimator.ofFloat(fraction, to).apply {
                        duration = Motion.EMPHASIZED
                        interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
                        addUpdateListener {
                            fraction = it.animatedValue as Float
                            invalidate()
                        }
                        start()
                    }
            } else {
                fraction = to
                invalidate()
            }

            val isMax = target == LEVELS.size - 1
            setStarsVisible(isMax)
            if (isMax) {
                spawnParticles()
            } else {
                particles.clear()
                invalidate()
            }
            contentDescription = "模型强度，${LEVELS[target]}"
            if (changed) onLevelChanged?.invoke(target)
        }

        fun reset() = setLevel(0, animate = true)

        // Max 档：滑块周围的粒子扩散。

        // 星点只在 Max 档显示，淡入淡出。
        private fun setStarsVisible(visible: Boolean) {
            val target = if (visible) 1f else 0f
            if (starsAlpha == target) return
            // 先停掉上一段淡入淡出（其 onEnd 会顺手停掉常驻循环），再按需重启循环。
            starsAnimator?.cancel()
            starsAnimator = null
            // 进入 Max 档时把常驻循环拉起来；淡出结束后再停掉，避免空转重绘。
            if (visible) ensureStarAnimator()
            starsAnimator =
                ValueAnimator.ofFloat(starsAlpha, target).apply {
                    duration = Motion.EMPHASIZED
                    addUpdateListener {
                        starsAlpha = it.animatedValue as Float
                        invalidate()
                    }
                    if (!visible) {
                        addListener(
                            object : AnimatorListenerAdapter() {
                                override fun onAnimationEnd(animation: Animator) {
                                    starAnimator?.cancel()
                                    starAnimator = null
                                }
                            },
                        )
                    }
                    start()
                }
        }

        private fun spawnParticles() {
            particles.clear()
            val centerY = height / 2f
            val left = knobRadius
            val right = width - knobRadius
            val knobX = left + (right - left) * fraction

            repeat(16) {
                val angle = Random.nextFloat() * 6.2832f
                val speed = dp(18f) + Random.nextFloat() * dp(26f)
                particles +=
                    Particle(
                        knobX,
                        centerY,
                        cos(angle) * speed,
                        sin(angle) * speed,
                        1f,
                        dp(1.4f) + Random.nextFloat() * dp(2.0f),
                        Random.nextFloat() < 0.4f,
                    )
            }

            if (particleAnimator?.isRunning != true) {
                particleAnimator =
                    ValueAnimator.ofFloat(0f, 1f).apply {
                        // 粒子循环不入 Motion 三档；位移按真实经过时间推进，
                        // 高刷屏上不会比 60Hz 跑得更快。
                        duration = PARTICLE_LOOP_MS
                        var lastPlayTime = 0L
                        addUpdateListener { anim ->
                            val now = anim.currentPlayTime
                            // 首帧没有上一帧时间，dt 记 0，避免一次跳变。
                            val dt = if (lastPlayTime == 0L) 0f else (now - lastPlayTime) / 1000f
                            lastPlayTime = now
                            particles.forEach { p ->
                                p.x += p.dx * dt
                                p.y += p.dy * dt
                                p.life -= dt * 1.1f
                            }
                            if (particles.isNotEmpty() && particles.all { it.life <= 0f }) {
                                particles.clear()
                                anim.cancel()
                            }
                            invalidate()
                        }
                        // 动画结束（含取消）时清掉残留粒子，避免停在极小 life 上继续画。
                        addListener(
                            object : AnimatorListenerAdapter() {
                                override fun onAnimationEnd(animation: Animator) {
                                    particles.clear()
                                }
                            },
                        )
                        start()
                    }
            }
        }

        private fun blend(
            a: Int,
            b: Int,
            ratio: Float,
        ): Int {
            val r = (Color.red(a) * ratio + Color.red(b) * (1 - ratio)).toInt()
            val g = (Color.green(a) * ratio + Color.green(b) * (1 - ratio)).toInt()
            val bl = (Color.blue(a) * ratio + Color.blue(b) * (1 - ratio)).toInt()
            return Color.rgb(r, g, bl)
        }

        companion object {
            /** 星点呼吸循环时长：常驻动画，不属于 Motion 的一次性过渡三档。 */
            private const val STAR_LOOP_MS = 2200L

            /** 粒子动画时长：按真实经过时间推进，需覆盖粒子寿命（约 1/1.1 秒）。 */
            private const val PARTICLE_LOOP_MS = 900L

            /** 五档：轻度 / 中 / 高 / 极高 / Max。 */
            val LEVELS = arrayOf("轻度", "中", "高", "极高", "Max")
        }
    }
