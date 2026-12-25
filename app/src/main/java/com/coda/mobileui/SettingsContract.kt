package com.coda.mobileui

/** 设置行的交互回调。key 形如 theme=1、accent=2、code_line_numbers。 */
interface SettingsActionListener {
    fun onRadioSelect(key: String)

    fun onToggleChange(
        key: String,
        checked: Boolean,
    )

    fun onValueClick(key: String)
}

/**
 * 设置行的最小高度（MD3 ListItem 规范，issue #1103）。
 *
 * 无副标题 56dp、带副标题 72dp；系统字号放大时按 fontScale 同步放大，
 * 下限 48dp（最小触控目标，见 dimens.xml 的 touch_min）。
 * 这里是"最小高"，标题自身换行或长副标题仍会把行撑得更高，不会被裁切。
 * 抽成纯函数，便于在 JVM 单元测试里钉住这三个数字。
 */
internal object SettingsRowHeight {
    // 规范数字用于纯 JVM 用例和 dimens 一致性校验；运行时统一读
    // values/dimens.xml 的 settings_row_min_height_*，避免 XML 与代码手工同步。
    const val SINGLE_LINE_DP = 56f
    const val TWO_LINE_DP = 72f
    const val FLOOR_DP = 48f

    /** 基础像素高按 fontScale 放大，并以最小触控目标为下限。 */
    fun scaledMinHeightPx(
        basePx: Int,
        fontScale: Float,
        floorPx: Int,
    ): Int = maxOf(floorPx, (basePx * fontScale + 0.5f).toInt())
}
