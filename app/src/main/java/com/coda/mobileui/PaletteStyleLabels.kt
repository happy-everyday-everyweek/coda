package com.coda.mobileui

import com.coda.palette.PaletteStyle

/**
 * 配色风格的中文名（设置页展示用）。
 *
 * 名称放在 UI 层而不是 [PaletteStyle] 里：那个枚举是纯计算包（`com.coda.palette`），
 * 第一期刻意保持它不依赖任何 Android/文案概念，只留持久化标识 `id`。
 */
internal object PaletteStyleLabels {
    fun name(style: PaletteStyle): String =
        when (style) {
            PaletteStyle.TONAL_SPOT -> "标准"
            PaletteStyle.VIBRANT -> "鲜艳"
            PaletteStyle.EXPRESSIVE -> "表现力"
            PaletteStyle.NEUTRAL -> "中性"
            PaletteStyle.MONOCHROME -> "单色"
            PaletteStyle.FIDELITY -> "忠实"
            PaletteStyle.CONTENT -> "内容"
            PaletteStyle.RAINBOW -> "彩虹"
            PaletteStyle.FRUIT_SALAD -> "撞色"
        }

    /** 每种风格一句说明（设置页副标题用）。 */
    fun description(style: PaletteStyle): String =
        when (style) {
            PaletteStyle.TONAL_SPOT -> "Material 3 默认观感"
            PaletteStyle.VIBRANT -> "主色更鲜艳"
            PaletteStyle.EXPRESSIVE -> "色相偏移，层次最明显"
            PaletteStyle.NEUTRAL -> "接近灰阶，保留种子色倾向"
            PaletteStyle.MONOCHROME -> "完全去色，只有明暗"
            PaletteStyle.FIDELITY -> "忠实于种子色"
            PaletteStyle.CONTENT -> "与忠实接近，彩度处理略异"
            PaletteStyle.RAINBOW -> "色相旋转，彩度保留"
            PaletteStyle.FRUIT_SALAD -> "色相偏移最极端"
        }
}
