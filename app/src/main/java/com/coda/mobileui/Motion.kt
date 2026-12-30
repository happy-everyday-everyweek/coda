package com.coda.mobileui

import android.view.animation.Interpolator
import android.view.animation.PathInterpolator
import androidx.compose.animation.core.CubicBezierEasing

/**
 * 固定时长的 View 动画及仍需 tween 的兼容入口，对齐 Material3 1.4.0 MotionTokens。
 * Compose 组件优先读主题的 [com.coda.mobileui.ui.CodaMotion]，不拿时长猜 spring 何时结束。
 */
object Motion {
    const val TAP = 100L // Short2
    const val QUICK = 150L // Short3
    const val EXIT = 200L // Short4
    const val STANDARD = 250L // Medium1
    const val EMPHASIZED = 350L // Medium3
    const val EXTRA_LONG = 1000L // ExtraLong4

    /** standard：Compose 与 View 共用一个 cubic-bezier，避免两套控制点漂移。 */
    val standardEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    val M3_STANDARD: Interpolator = Interpolator(standardEasing::transform)

    /** 入场减速、退场加速，强调减速用于松手落位。仅在 View 端初始化平台对象。 */
    val standardDecelerate: Interpolator by lazy { PathInterpolator(0f, 0f, 0f, 1f) }
    val standardAccelerate: Interpolator by lazy { PathInterpolator(0.3f, 0f, 1f, 1f) }
    val emphasizedDecelerate: Interpolator by lazy { PathInterpolator(0.05f, 0.7f, 0.1f, 1f) }
}
