/*
 * Copyright 2021 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.coda.palette

import com.coda.palette.dynamiccolor.DynamicScheme
import com.coda.palette.dynamiccolor.MaterialDynamicColors
import com.coda.palette.hct.Hct

/**
 * 种子色 → 完整 MD3 色板。
 *
 * 纯函数，零 Android 依赖：不碰 `Context`、不碰资源、不碰 `Build.VERSION`，因此可以在
 * JVM 单测里直接跑，也因此在任何 API 级别上行为一致（minSdk 26 起全版本可用，不依赖
 * `DynamicColors`）。
 *
 * 唯一的可变状态是 [colors] 这个无状态单例，它的方法全部只读 `scheme` 参数。
 */
object SeedPaletteGenerator {
    /**
     * 对比度档位，取值与 MD3 一致：`-1.0` 低、`0.0` 标准、`1.0` 高。
     *
     * 上游把档位当连续值用，但 Material 规范只定义了三档；这里只暴露三个常量，
     * 避免调用方传入未定义的中间值得到没人验证过的配色。
     */
    const val CONTRAST_LOW: Double = -1.0

    /** 标准对比度，默认档。 */
    const val CONTRAST_STANDARD: Double = 0.0

    /** 高对比度（无障碍场景）。 */
    const val CONTRAST_HIGH: Double = 1.0

    private val colors = MaterialDynamicColors()

    /**
     * 生成色板。
     *
     * @param seedArgb 种子色，ARGB。只用色相与彩度，明度会被风格规则重新映射，
     *   所以 `#3A7BD5` 与它变暗/变亮后的版本会得到相近的色板——这是 MD3 的预期行为。
     * @param style 配色风格，见 [PaletteStyle]。
     * @param isDark 是否深色。true 时同一角色的 tone 会整体反向。
     * @param contrastLevel 对比度档位，用 [CONTRAST_LOW] / [CONTRAST_STANDARD] /
     *   [CONTRAST_HIGH]。
     */
    @JvmStatic
    @JvmOverloads
    fun generate(
        seedArgb: Int,
        style: PaletteStyle = PaletteStyle.DEFAULT,
        isDark: Boolean = false,
        contrastLevel: Double = CONTRAST_STANDARD,
    ): SeedPalette {
        val scheme = style.scheme(Hct.fromInt(seedArgb), isDark, contrastLevel)
        return fromScheme(scheme)
    }

    /** 把上游 scheme 摊平成 [SeedPalette]。角色名与 `md3_*` 资源一一对应。 */
    internal fun fromScheme(scheme: DynamicScheme): SeedPalette =
        SeedPalette(
            primary = colors.primary().getArgb(scheme),
            onPrimary = colors.onPrimary().getArgb(scheme),
            primaryContainer = colors.primaryContainer().getArgb(scheme),
            onPrimaryContainer = colors.onPrimaryContainer().getArgb(scheme),
            secondary = colors.secondary().getArgb(scheme),
            onSecondary = colors.onSecondary().getArgb(scheme),
            secondaryContainer = colors.secondaryContainer().getArgb(scheme),
            onSecondaryContainer = colors.onSecondaryContainer().getArgb(scheme),
            tertiary = colors.tertiary().getArgb(scheme),
            onTertiary = colors.onTertiary().getArgb(scheme),
            tertiaryContainer = colors.tertiaryContainer().getArgb(scheme),
            onTertiaryContainer = colors.onTertiaryContainer().getArgb(scheme),
            surface = colors.surface().getArgb(scheme),
            onSurface = colors.onSurface().getArgb(scheme),
            surfaceVariant = colors.surfaceVariant().getArgb(scheme),
            onSurfaceVariant = colors.onSurfaceVariant().getArgb(scheme),
            surfaceContainerLowest = colors.surfaceContainerLowest().getArgb(scheme),
            surfaceContainerLow = colors.surfaceContainerLow().getArgb(scheme),
            surfaceContainer = colors.surfaceContainer().getArgb(scheme),
            surfaceContainerHigh = colors.surfaceContainerHigh().getArgb(scheme),
            surfaceContainerHighest = colors.surfaceContainerHighest().getArgb(scheme),
            outline = colors.outline().getArgb(scheme),
            outlineVariant = colors.outlineVariant().getArgb(scheme),
            error = colors.error().getArgb(scheme),
            onError = colors.onError().getArgb(scheme),
            errorContainer = colors.errorContainer().getArgb(scheme),
            onErrorContainer = colors.onErrorContainer().getArgb(scheme),
        )
}
