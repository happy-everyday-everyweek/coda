package com.coda.mobileui

import android.view.animation.Interpolator
import android.view.animation.PathInterpolator

/**
 * 动效 token，取自 dsh-Go 的 AppMotion（ccch1mneyyy/dsh-Go，19k stars）。
 *
 * 原则是「安静、短、跟手」：反馈类 ≤160ms，结构类 240–340ms。
 * 抽屉、胶囊这类跟手后落位的运动用 glide（iOS 式长尾减速），
 * 不用线性插值——线性走完会显得生硬，尾部也没有缓慢收住的感觉。
 *
 * 曲线统一用平台自带的 [PathInterpolator]：它从 API 21 起可用，而本应用
 * `minSdk = 26`（见 app/build.gradle.kts），不存在低版本设备在首次触摸时
 * 触发 NoClassDefFoundError 的可能（OCR #886 的担心在本工程不成立），
 * 因此不需要再引 androidx 的兼容实现。
 */
object Motion {
    /** 淡入淡出、图标切换。 */
    const val QUICK = 160L

    /** 小块展开收起、列表项进出。 */
    const val STANDARD = 240L

    /** 抽屉落位、胶囊变形。 */
    const val EMPHASIZED = 340L

    /** 旧版 Material(M2) fast-out-slow-in：cubic-bezier(.4, 0, .2, 1)。 */
    val STD: Interpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)

    /** M3 standard：cubic-bezier(.2, 0, 0, 1)。 */
    val M3_STANDARD: Interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)

    /** 跟手后落位：cubic-bezier(.32, .72, 0, 1)，长尾减速。 */
    val GLIDE: Interpolator = PathInterpolator(0.32f, 0.72f, 0f, 1f)
}
