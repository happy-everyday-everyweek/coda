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
import com.coda.palette.hct.Hct
import com.coda.palette.scheme.SchemeContent
import com.coda.palette.scheme.SchemeExpressive
import com.coda.palette.scheme.SchemeFidelity
import com.coda.palette.scheme.SchemeFruitSalad
import com.coda.palette.scheme.SchemeMonochrome
import com.coda.palette.scheme.SchemeNeutral
import com.coda.palette.scheme.SchemeRainbow
import com.coda.palette.scheme.SchemeTonalSpot
import com.coda.palette.scheme.SchemeVibrant

/**
 * 配色风格（Material 3 `Variant` 的本项目子集）。
 *
 * 每个风格对应上游 material-color-utilities 的一个 `Scheme*` 实现，决定同一颗种子色
 * 如何映射成主/次/三级调色板的色相与彩度。风格是纯计算参数，不含任何 Android 依赖，
 * 因此可以在 JVM 单测里逐值断言。
 *
 * [id] 是持久化标识：写进 SharedPreferences，**一旦发布就不能改**，否则老用户的风格
 * 会静默回落到默认值。新增风格只能往后追加。
 */
enum class PaletteStyle(
    val id: String,
    internal val displayName: String,
) {
    /** 默认风格，MD3 基线观感，与 Android 12 的 Material You 一致。 */
    TONAL_SPOT("tonal_spot", "色调点缀"),

    /** 高彩度，主色更艳，适合想要强视觉主张的场景。 */
    VIBRANT("vibrant", "鲜艳"),

    /** 色相大幅偏移，主/次/三级拉开距离，层次最明显。 */
    EXPRESSIVE("expressive", "表现力"),

    /** 极低彩度，接近灰阶但保留种子色的色相倾向。 */
    NEUTRAL("neutral", "中性"),

    /** 完全去色，只有明度信息，主色恒定落在纯黑/纯白。 */
    MONOCHROME("monochrome", "单色"),

    /** 忠实于种子色本身的彩度，不做降饱和处理。 */
    FIDELITY("fidelity", "还原"),

    /** 与 [FIDELITY] 相近，但对种子色的彩度处理略有差异。 */
    CONTENT("content", "内容"),

    /** 色相旋转，主色与种子色色相不同但彩度保留。 */
    RAINBOW("rainbow", "彩虹"),

    /** 色相偏移更极端，冷暖对比最强。 */
    FRUIT_SALAD("fruit_salad", "水果沙拉"),
    ;

    /**
     * 用本风格构造上游 scheme。
     *
     * 只使用三参构造：`contrastLevel` 由调用方给，`specVersion` / `platform` 走
     * 上游默认值（SPEC_2021 + PHONE），与第一期只上 SPEC_2021 的约定一致。
     */
    internal fun scheme(
        seed: Hct,
        isDark: Boolean,
        contrastLevel: Double,
    ): DynamicScheme =
        when (this) {
            TONAL_SPOT -> SchemeTonalSpot(seed, isDark, contrastLevel)
            VIBRANT -> SchemeVibrant(seed, isDark, contrastLevel)
            EXPRESSIVE -> SchemeExpressive(seed, isDark, contrastLevel)
            NEUTRAL -> SchemeNeutral(seed, isDark, contrastLevel)
            MONOCHROME -> SchemeMonochrome(seed, isDark, contrastLevel)
            FIDELITY -> SchemeFidelity(seed, isDark, contrastLevel)
            CONTENT -> SchemeContent(seed, isDark, contrastLevel)
            RAINBOW -> SchemeRainbow(seed, isDark, contrastLevel)
            FRUIT_SALAD -> SchemeFruitSalad(seed, isDark, contrastLevel)
        }

    companion object {
        /** 默认风格。老用户没有 `palette_style` 键时读到的就是这个。 */
        val DEFAULT: PaletteStyle = TONAL_SPOT

        /**
         * 按持久化标识查风格，认不出就回落到 [DEFAULT]。
         *
         * 回落到默认而不是抛异常：风格键可能来自更早/更晚版本的安装包，用户不该因为
         * 一个无法识别的字符串就看到崩溃。
         */
        @JvmStatic
        fun fromId(id: String?): PaletteStyle = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}
