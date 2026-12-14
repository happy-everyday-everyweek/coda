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

/**
 * 一套完整 MD3 色板：种子色经某个 [PaletteStyle] 映射后的 27 个角色色值。
 *
 * 前 23 个字段与 `res/values/colors.xml` 里的 23 个 `md3_*` 资源一一对应（顺序也一致），
 * 这样「生成结果」和「静态色板」可以直接逐项对照，不会出现某个角色两边对不上的情况。
 * 另外 4 个是 tertiary 系列：`colors.xml` 目前没有对应资源，但色板预览的三段弧要画
 * `tertiaryContainer`，issue 的验收也要求 tertiary 随种子色变化，所以必须生成。
 *
 * 全部是 `Int` 类型的 ARGB 值，不可变，可安全跨线程传递与缓存。
 */
data class SeedPalette(
    val primary: Int,
    val onPrimary: Int,
    val primaryContainer: Int,
    val onPrimaryContainer: Int,
    val secondary: Int,
    val onSecondary: Int,
    val secondaryContainer: Int,
    val onSecondaryContainer: Int,
    val tertiary: Int,
    val onTertiary: Int,
    val tertiaryContainer: Int,
    val onTertiaryContainer: Int,
    val surface: Int,
    val onSurface: Int,
    val surfaceVariant: Int,
    val onSurfaceVariant: Int,
    val surfaceContainerLowest: Int,
    val surfaceContainerLow: Int,
    val surfaceContainer: Int,
    val surfaceContainerHigh: Int,
    val surfaceContainerHighest: Int,
    val outline: Int,
    val outlineVariant: Int,
    val error: Int,
    val onError: Int,
    val errorContainer: Int,
    val onErrorContainer: Int,
)
