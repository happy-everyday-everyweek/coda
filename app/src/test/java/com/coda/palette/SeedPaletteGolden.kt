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
 * 参考输出（golden data），由 material-color-utilities 官方实现实际跑出来。
 *
 * 这些值**不是**手工填的，也不是从本仓库的 vendor 副本回读的：它们来自
 * `com.google.android.material:material:1.13.0` AAR 里打包的
 * `com.google.android.material.color.utilities.*`（Google 官方发布的字节码），
 * 与上游 `material-foundation/material-color-utilities` 的 `java/` 同源。
 * 因此用它断言 vendor 副本，验的是「我们的移植没有偏离官方实现」，而不是自证。
 *
 * 生成方式：对 `#3A7BD5` 依次跑 9 种风格 × 明暗 2 档 × 对比度 0，
 * 每种组合取 27 个角色，共 18 组 × 27 = 486 个色值。
 *
 * 顺序固定为 [SeedPalette] 的字段声明顺序，即 `md3_*` 资源顺序。
 */
internal object SeedPaletteGolden {
    /** 这些 golden 值统一用的种子色。 */
    const val SEED: Int = 0xFF3A7BD5.toInt()

    /** 角色名，与 [SeedPalette] 字段一一对应，让断言失败时看得懂是哪一项。 */
    val ROLE_NAMES: List<String> =
        listOf(
            "primary",
            "onPrimary",
            "primaryContainer",
            "onPrimaryContainer",
            "secondary",
            "onSecondary",
            "secondaryContainer",
            "onSecondaryContainer",
            "tertiary",
            "onTertiary",
            "tertiaryContainer",
            "onTertiaryContainer",
            "surface",
            "onSurface",
            "surfaceVariant",
            "onSurfaceVariant",
            "surfaceContainerLowest",
            "surfaceContainerLow",
            "surfaceContainer",
            "surfaceContainerHigh",
            "surfaceContainerHighest",
            "outline",
            "outlineVariant",
            "error",
            "onError",
            "errorContainer",
            "onErrorContainer",
        )

    /** key 形如 `tonal_spot_light`：风格 id + 明暗。 */
    val PALETTES: Map<String, List<Int>> =
        linkedMapOf(
            "tonal_spot_light" to
                listOf(
                    0xFF405F90.toInt(), // primary
                    0xFFFFFFFF.toInt(), // onPrimary
                    0xFFD6E3FF.toInt(), // primaryContainer
                    0xFF264777.toInt(), // onPrimaryContainer
                    0xFF555F71.toInt(), // secondary
                    0xFFFFFFFF.toInt(), // onSecondary
                    0xFFD9E3F9.toInt(), // secondaryContainer
                    0xFF3E4758.toInt(), // onSecondaryContainer
                    0xFF6F5675.toInt(), // tertiary
                    0xFFFFFFFF.toInt(), // onTertiary
                    0xFFF9D8FD.toInt(), // tertiaryContainer
                    0xFF563E5C.toInt(), // onTertiaryContainer
                    0xFFF9F9FF.toInt(), // surface
                    0xFF191C20.toInt(), // onSurface
                    0xFFE0E2EC.toInt(), // surfaceVariant
                    0xFF44474E.toInt(), // onSurfaceVariant
                    0xFFFFFFFF.toInt(), // surfaceContainerLowest
                    0xFFF3F3FA.toInt(), // surfaceContainerLow
                    0xFFEDEDF4.toInt(), // surfaceContainer
                    0xFFE7E8EE.toInt(), // surfaceContainerHigh
                    0xFFE2E2E9.toInt(), // surfaceContainerHighest
                    0xFF74777F.toInt(), // outline
                    0xFFC4C6CF.toInt(), // outlineVariant
                    0xFFBA1A1A.toInt(), // error
                    0xFFFFFFFF.toInt(), // onError
                    0xFFFFDAD6.toInt(), // errorContainer
                    0xFF93000A.toInt(), // onErrorContainer
                ),
            "tonal_spot_dark" to
                listOf(
                    0xFFA9C7FF.toInt(), // primary
                    0xFF08305F.toInt(), // onPrimary
                    0xFF264777.toInt(), // primaryContainer
                    0xFFD6E3FF.toInt(), // onPrimaryContainer
                    0xFFBDC7DC.toInt(), // secondary
                    0xFF283141.toInt(), // onSecondary
                    0xFF3E4758.toInt(), // secondaryContainer
                    0xFFD9E3F9.toInt(), // onSecondaryContainer
                    0xFFDCBCE1.toInt(), // tertiary
                    0xFF3F2845.toInt(), // onTertiary
                    0xFF563E5C.toInt(), // tertiaryContainer
                    0xFFF9D8FD.toInt(), // onTertiaryContainer
                    0xFF111318.toInt(), // surface
                    0xFFE2E2E9.toInt(), // onSurface
                    0xFF44474E.toInt(), // surfaceVariant
                    0xFFC4C6CF.toInt(), // onSurfaceVariant
                    0xFF0C0E13.toInt(), // surfaceContainerLowest
                    0xFF191C20.toInt(), // surfaceContainerLow
                    0xFF1D2024.toInt(), // surfaceContainer
                    0xFF282A2F.toInt(), // surfaceContainerHigh
                    0xFF33353A.toInt(), // surfaceContainerHighest
                    0xFF8E9099.toInt(), // outline
                    0xFF44474E.toInt(), // outlineVariant
                    0xFFFFB4AB.toInt(), // error
                    0xFF690005.toInt(), // onError
                    0xFF93000A.toInt(), // errorContainer
                    0xFFFFDAD6.toInt(), // onErrorContainer
                ),
            "vibrant_light" to
                listOf(
                    0xFF005DB7.toInt(), // primary
                    0xFFFFFFFF.toInt(), // onPrimary
                    0xFFD6E3FF.toInt(), // primaryContainer
                    0xFF00468C.toInt(), // onPrimaryContainer
                    0xFF575C7E.toInt(), // secondary
                    0xFFFFFFFF.toInt(), // onSecondary
                    0xFFDEE1FF.toInt(), // secondaryContainer
                    0xFF3F4565.toInt(), // onSecondaryContainer
                    0xFF5F588A.toInt(), // tertiary
                    0xFFFFFFFF.toInt(), // onTertiary
                    0xFFE5DEFF.toInt(), // tertiaryContainer
                    0xFF474070.toInt(), // onTertiaryContainer
                    0xFFF9F9FF.toInt(), // surface
                    0xFF171C25.toInt(), // onSurface
                    0xFFDDE2F2.toInt(), // surfaceVariant
                    0xFF414753.toInt(), // onSurfaceVariant
                    0xFFFFFFFF.toInt(), // surfaceContainerLowest
                    0xFFF0F3FF.toInt(), // surfaceContainerLow
                    0xFFEAEEFA.toInt(), // surfaceContainer
                    0xFFE4E8F5.toInt(), // surfaceContainerHigh
                    0xFFDFE2EF.toInt(), // surfaceContainerHighest
                    0xFF717785.toInt(), // outline
                    0xFFC1C6D6.toInt(), // outlineVariant
                    0xFFBA1A1A.toInt(), // error
                    0xFFFFFFFF.toInt(), // onError
                    0xFFFFDAD6.toInt(), // errorContainer
                    0xFF93000A.toInt(), // onErrorContainer
                ),
            "vibrant_dark" to
                listOf(
                    0xFFA9C7FF.toInt(), // primary
                    0xFF003063.toInt(), // onPrimary
                    0xFF00468C.toInt(), // primaryContainer
                    0xFFD6E3FF.toInt(), // onPrimaryContainer
                    0xFFBFC4EB.toInt(), // secondary
                    0xFF292E4D.toInt(), // onSecondary
                    0xFF3F4565.toInt(), // secondaryContainer
                    0xFFDEE1FF.toInt(), // onSecondaryContainer
                    0xFFC8C0F8.toInt(), // tertiary
                    0xFF302A58.toInt(), // onTertiary
                    0xFF474070.toInt(), // tertiaryContainer
                    0xFFE5DEFF.toInt(), // onTertiaryContainer
                    0xFF0F131C.toInt(), // surface
                    0xFFDFE2EF.toInt(), // onSurface
                    0xFF414753.toInt(), // surfaceVariant
                    0xFFC1C6D6.toInt(), // onSurfaceVariant
                    0xFF0A0E17.toInt(), // surfaceContainerLowest
                    0xFF171C25.toInt(), // surfaceContainerLow
                    0xFF1B2029.toInt(), // surfaceContainer
                    0xFF252A33.toInt(), // surfaceContainerHigh
                    0xFF30353E.toInt(), // surfaceContainerHighest
                    0xFF8B919F.toInt(), // outline
                    0xFF414753.toInt(), // outlineVariant
                    0xFFFFB4AB.toInt(), // error
                    0xFF690005.toInt(), // onError
                    0xFF93000A.toInt(), // errorContainer
                    0xFFFFDAD6.toInt(), // onErrorContainer
                ),
            "expressive_light" to
                listOf(
                    0xFF3A6931.toInt(), // primary
                    0xFFFFFFFF.toInt(), // onPrimary
                    0xFFBBF1AA.toInt(), // primaryContainer
                    0xFF23501B.toInt(), // onPrimaryContainer
                    0xFF7C5264.toInt(), // secondary
                    0xFFFFFFFF.toInt(), // onSecondary
                    0xFFFFD8E7.toInt(), // secondaryContainer
                    0xFF613B4D.toInt(), // onSecondaryContainer
                    0xFF535C8B.toInt(), // tertiary
                    0xFFFFFFFF.toInt(), // onTertiary
                    0xFFDEE1FF.toInt(), // tertiaryContainer
                    0xFF3B4472.toInt(), // onTertiaryContainer
                    0xFFFBF8FF.toInt(), // surface
                    0xFF1A1B23.toInt(), // onSurface
                    0xFFE1E1F3.toInt(), // surfaceVariant
                    0xFF444654.toInt(), // onSurfaceVariant
                    0xFFFFFFFF.toInt(), // surfaceContainerLowest
                    0xFFF4F2FD.toInt(), // surfaceContainerLow
                    0xFFEEEDF8.toInt(), // surfaceContainer
                    0xFFE8E7F2.toInt(), // surfaceContainerHigh
                    0xFFE3E1EC.toInt(), // surfaceContainerHighest
                    0xFF757685.toInt(), // outline
                    0xFFC5C5D6.toInt(), // outlineVariant
                    0xFFBA1A1A.toInt(), // error
                    0xFFFFFFFF.toInt(), // onError
                    0xFFFFDAD6.toInt(), // errorContainer
                    0xFF93000A.toInt(), // onErrorContainer
                ),
            "expressive_dark" to
                listOf(
                    0xFFA0D490.toInt(), // primary
                    0xFF093906.toInt(), // onPrimary
                    0xFF23501B.toInt(), // primaryContainer
                    0xFFBBF1AA.toInt(), // onPrimaryContainer
                    0xFFECB8CD.toInt(), // secondary
                    0xFF482536.toInt(), // onSecondary
                    0xFF613B4D.toInt(), // secondaryContainer
                    0xFFFFD8E7.toInt(), // onSecondaryContainer
                    0xFFBBC4FA.toInt(), // tertiary
                    0xFF242D5A.toInt(), // onTertiary
                    0xFF3B4472.toInt(), // tertiaryContainer
                    0xFFDEE1FF.toInt(), // onTertiaryContainer
                    0xFF12131A.toInt(), // surface
                    0xFFE3E1EC.toInt(), // onSurface
                    0xFF444654.toInt(), // surfaceVariant
                    0xFFC5C5D6.toInt(), // onSurfaceVariant
                    0xFF0D0E15.toInt(), // surfaceContainerLowest
                    0xFF1A1B23.toInt(), // surfaceContainerLow
                    0xFF1E1F27.toInt(), // surfaceContainer
                    0xFF292931.toInt(), // surfaceContainerHigh
                    0xFF33343C.toInt(), // surfaceContainerHighest
                    0xFF8E909F.toInt(), // outline
                    0xFF444654.toInt(), // outlineVariant
                    0xFFFFB4AB.toInt(), // error
                    0xFF690005.toInt(), // onError
                    0xFF93000A.toInt(), // errorContainer
                    0xFFFFDAD6.toInt(), // onErrorContainer
                ),
            "neutral_light" to
                listOf(
                    0xFF585E6C.toInt(), // primary
                    0xFFFFFFFF.toInt(), // onPrimary
                    0xFFDDE2F2.toInt(), // primaryContainer
                    0xFF414753.toInt(), // onPrimaryContainer
                    0xFF5B5E66.toInt(), // secondary
                    0xFFFFFFFF.toInt(), // onSecondary
                    0xFFE0E2EC.toInt(), // secondaryContainer
                    0xFF44474E.toInt(), // onSecondaryContainer
                    0xFF555F71.toInt(), // tertiary
                    0xFFFFFFFF.toInt(), // onTertiary
                    0xFFD9E3F9.toInt(), // tertiaryContainer
                    0xFF3E4758.toInt(), // onTertiaryContainer
                    0xFFFBF8FA.toInt(), // surface
                    0xFF1B1B1D.toInt(), // onSurface
                    0xFFE4E2E3.toInt(), // surfaceVariant
                    0xFF474648.toInt(), // onSurfaceVariant
                    0xFFFFFFFF.toInt(), // surfaceContainerLowest
                    0xFFF6F3F4.toInt(), // surfaceContainerLow
                    0xFFF0EDEE.toInt(), // surfaceContainer
                    0xFFEAE7E9.toInt(), // surfaceContainerHigh
                    0xFFE4E2E3.toInt(), // surfaceContainerHighest
                    0xFF787778.toInt(), // outline
                    0xFFC8C6C7.toInt(), // outlineVariant
                    0xFFBA1A1A.toInt(), // error
                    0xFFFFFFFF.toInt(), // onError
                    0xFFFFDAD6.toInt(), // errorContainer
                    0xFF93000A.toInt(), // onErrorContainer
                ),
            "neutral_dark" to
                listOf(
                    0xFFC1C6D6.toInt(), // primary
                    0xFF2B313C.toInt(), // onPrimary
                    0xFF414753.toInt(), // primaryContainer
                    0xFFDDE2F2.toInt(), // onPrimaryContainer
                    0xFFC4C6CF.toInt(), // secondary
                    0xFF2D3038.toInt(), // onSecondary
                    0xFF44474E.toInt(), // secondaryContainer
                    0xFFE0E2EC.toInt(), // onSecondaryContainer
                    0xFFBDC7DC.toInt(), // tertiary
                    0xFF283141.toInt(), // onTertiary
                    0xFF3E4758.toInt(), // tertiaryContainer
                    0xFFD9E3F9.toInt(), // onTertiaryContainer
                    0xFF131315.toInt(), // surface
                    0xFFE4E2E3.toInt(), // onSurface
                    0xFF474648.toInt(), // surfaceVariant
                    0xFFC8C6C7.toInt(), // onSurfaceVariant
                    0xFF0E0E0F.toInt(), // surfaceContainerLowest
                    0xFF1B1B1D.toInt(), // surfaceContainerLow
                    0xFF1F1F21.toInt(), // surfaceContainer
                    0xFF2A2A2B.toInt(), // surfaceContainerHigh
                    0xFF353536.toInt(), // surfaceContainerHighest
                    0xFF929092.toInt(), // outline
                    0xFF474648.toInt(), // outlineVariant
                    0xFFFFB4AB.toInt(), // error
                    0xFF690005.toInt(), // onError
                    0xFF93000A.toInt(), // errorContainer
                    0xFFFFDAD6.toInt(), // onErrorContainer
                ),
            "monochrome_light" to
                listOf(
                    0xFF000000.toInt(), // primary
                    0xFFE2E2E2.toInt(), // onPrimary
                    0xFF3B3B3B.toInt(), // primaryContainer
                    0xFFFFFFFF.toInt(), // onPrimaryContainer
                    0xFF5E5E5E.toInt(), // secondary
                    0xFFFFFFFF.toInt(), // onSecondary
                    0xFFD4D4D4.toInt(), // secondaryContainer
                    0xFF1B1B1B.toInt(), // onSecondaryContainer
                    0xFF3B3B3B.toInt(), // tertiary
                    0xFFE2E2E2.toInt(), // onTertiary
                    0xFF747474.toInt(), // tertiaryContainer
                    0xFFFFFFFF.toInt(), // onTertiaryContainer
                    0xFFF9F9F9.toInt(), // surface
                    0xFF1B1B1B.toInt(), // onSurface
                    0xFFE2E2E2.toInt(), // surfaceVariant
                    0xFF474747.toInt(), // onSurfaceVariant
                    0xFFFFFFFF.toInt(), // surfaceContainerLowest
                    0xFFF3F3F3.toInt(), // surfaceContainerLow
                    0xFFEEEEEE.toInt(), // surfaceContainer
                    0xFFE8E8E8.toInt(), // surfaceContainerHigh
                    0xFFE2E2E2.toInt(), // surfaceContainerHighest
                    0xFF777777.toInt(), // outline
                    0xFFC6C6C6.toInt(), // outlineVariant
                    0xFFBA1A1A.toInt(), // error
                    0xFFFFFFFF.toInt(), // onError
                    0xFFFFDAD6.toInt(), // errorContainer
                    0xFF410002.toInt(), // onErrorContainer
                ),
            "monochrome_dark" to
                listOf(
                    0xFFFFFFFF.toInt(), // primary
                    0xFF1B1B1B.toInt(), // onPrimary
                    0xFFD4D4D4.toInt(), // primaryContainer
                    0xFF000000.toInt(), // onPrimaryContainer
                    0xFFC6C6C6.toInt(), // secondary
                    0xFF1B1B1B.toInt(), // onSecondary
                    0xFF474747.toInt(), // secondaryContainer
                    0xFFE2E2E2.toInt(), // onSecondaryContainer
                    0xFFE2E2E2.toInt(), // tertiary
                    0xFF1B1B1B.toInt(), // onTertiary
                    0xFF919191.toInt(), // tertiaryContainer
                    0xFF000000.toInt(), // onTertiaryContainer
                    0xFF131313.toInt(), // surface
                    0xFFE2E2E2.toInt(), // onSurface
                    0xFF474747.toInt(), // surfaceVariant
                    0xFFC6C6C6.toInt(), // onSurfaceVariant
                    0xFF0E0E0E.toInt(), // surfaceContainerLowest
                    0xFF1B1B1B.toInt(), // surfaceContainerLow
                    0xFF1F1F1F.toInt(), // surfaceContainer
                    0xFF2A2A2A.toInt(), // surfaceContainerHigh
                    0xFF353535.toInt(), // surfaceContainerHighest
                    0xFF919191.toInt(), // outline
                    0xFF474747.toInt(), // outlineVariant
                    0xFFFFB4AB.toInt(), // error
                    0xFF690005.toInt(), // onError
                    0xFF93000A.toInt(), // errorContainer
                    0xFFFFDAD6.toInt(), // onErrorContainer
                ),
            "fidelity_light" to
                listOf(
                    0xFF005BB2.toInt(), // primary
                    0xFFFFFFFF.toInt(), // onPrimary
                    0xFF3174CE.toInt(), // primaryContainer
                    0xFFFEFCFF.toInt(), // onPrimaryContainer
                    0xFF4B5F82.toInt(), // secondary
                    0xFFFFFFFF.toInt(), // onSecondary
                    0xFFC0D5FE.toInt(), // secondaryContainer
                    0xFF485C7F.toInt(), // onSecondaryContainer
                    0xFF8A4C00.toInt(), // tertiary
                    0xFFFFFFFF.toInt(), // onTertiary
                    0xFFAE6100.toInt(), // tertiaryContainer
                    0xFFFFFBFF.toInt(), // onTertiaryContainer
                    0xFFF9F9FF.toInt(), // surface
                    0xFF191C21.toInt(), // onSurface
                    0xFFDEE2F0.toInt(), // surfaceVariant
                    0xFF424752.toInt(), // onSurfaceVariant
                    0xFFFFFFFF.toInt(), // surfaceContainerLowest
                    0xFFF2F3FB.toInt(), // surfaceContainerLow
                    0xFFECEDF5.toInt(), // surfaceContainer
                    0xFFE7E8F0.toInt(), // surfaceContainerHigh
                    0xFFE1E2EA.toInt(), // surfaceContainerHighest
                    0xFF727783.toInt(), // outline
                    0xFFC2C6D4.toInt(), // outlineVariant
                    0xFFBA1A1A.toInt(), // error
                    0xFFFFFFFF.toInt(), // onError
                    0xFFFFDAD6.toInt(), // errorContainer
                    0xFF93000A.toInt(), // onErrorContainer
                ),
            "fidelity_dark" to
                listOf(
                    0xFFA9C7FF.toInt(), // primary
                    0xFF003063.toInt(), // onPrimary
                    0xFF5391EC.toInt(), // primaryContainer
                    0xFF000F27.toInt(), // onPrimaryContainer
                    0xFFB2C7F0.toInt(), // secondary
                    0xFF1B3151.toInt(), // onSecondary
                    0xFF35496C.toInt(), // secondaryContainer
                    0xFFA4B9E1.toInt(), // onSecondaryContainer
                    0xFFFFB877.toInt(), // tertiary
                    0xFF4C2700.toInt(), // onTertiary
                    0xFFD17C1E.toInt(), // tertiaryContainer
                    0xFF1B0A00.toInt(), // onTertiaryContainer
                    0xFF111319.toInt(), // surface
                    0xFFE1E2EA.toInt(), // onSurface
                    0xFF424752.toInt(), // surfaceVariant
                    0xFFC2C6D4.toInt(), // onSurfaceVariant
                    0xFF0B0E14.toInt(), // surfaceContainerLowest
                    0xFF191C21.toInt(), // surfaceContainerLow
                    0xFF1D2025.toInt(), // surfaceContainer
                    0xFF272A30.toInt(), // surfaceContainerHigh
                    0xFF32353B.toInt(), // surfaceContainerHighest
                    0xFF8C919D.toInt(), // outline
                    0xFF424752.toInt(), // outlineVariant
                    0xFFFFB4AB.toInt(), // error
                    0xFF690005.toInt(), // onError
                    0xFF93000A.toInt(), // errorContainer
                    0xFFFFDAD6.toInt(), // onErrorContainer
                ),
            "content_light" to
                listOf(
                    0xFF005BB2.toInt(), // primary
                    0xFFFFFFFF.toInt(), // onPrimary
                    0xFF3174CE.toInt(), // primaryContainer
                    0xFFFEFCFF.toInt(), // onPrimaryContainer
                    0xFF4B5F82.toInt(), // secondary
                    0xFFFFFFFF.toInt(), // onSecondary
                    0xFFC0D5FE.toInt(), // secondaryContainer
                    0xFF485C7F.toInt(), // onSecondaryContainer
                    0xFF853E96.toInt(), // tertiary
                    0xFFFFFFFF.toInt(), // onTertiary
                    0xFFA157B1.toInt(), // tertiaryContainer
                    0xFFFFFBFF.toInt(), // onTertiaryContainer
                    0xFFF9F9FF.toInt(), // surface
                    0xFF191C21.toInt(), // onSurface
                    0xFFDEE2F0.toInt(), // surfaceVariant
                    0xFF424752.toInt(), // onSurfaceVariant
                    0xFFFFFFFF.toInt(), // surfaceContainerLowest
                    0xFFF2F3FB.toInt(), // surfaceContainerLow
                    0xFFECEDF5.toInt(), // surfaceContainer
                    0xFFE7E8F0.toInt(), // surfaceContainerHigh
                    0xFFE1E2EA.toInt(), // surfaceContainerHighest
                    0xFF727783.toInt(), // outline
                    0xFFC2C6D4.toInt(), // outlineVariant
                    0xFFBA1A1A.toInt(), // error
                    0xFFFFFFFF.toInt(), // onError
                    0xFFFFDAD6.toInt(), // errorContainer
                    0xFF93000A.toInt(), // onErrorContainer
                ),
            "content_dark" to
                listOf(
                    0xFFA9C7FF.toInt(), // primary
                    0xFF003063.toInt(), // onPrimary
                    0xFF5391EC.toInt(), // primaryContainer
                    0xFF000F27.toInt(), // onPrimaryContainer
                    0xFFB2C7F0.toInt(), // secondary
                    0xFF1B3151.toInt(), // onSecondary
                    0xFF35496C.toInt(), // secondaryContainer
                    0xFFA4B9E1.toInt(), // onSecondaryContainer
                    0xFFF4AEFF.toInt(), // tertiary
                    0xFF530866.toInt(), // onTertiary
                    0xFFC074CF.toInt(), // tertiaryContainer
                    0xFF200029.toInt(), // onTertiaryContainer
                    0xFF111319.toInt(), // surface
                    0xFFE1E2EA.toInt(), // onSurface
                    0xFF424752.toInt(), // surfaceVariant
                    0xFFC2C6D4.toInt(), // onSurfaceVariant
                    0xFF0B0E14.toInt(), // surfaceContainerLowest
                    0xFF191C21.toInt(), // surfaceContainerLow
                    0xFF1D2025.toInt(), // surfaceContainer
                    0xFF272A30.toInt(), // surfaceContainerHigh
                    0xFF32353B.toInt(), // surfaceContainerHighest
                    0xFF8C919D.toInt(), // outline
                    0xFF424752.toInt(), // outlineVariant
                    0xFFFFB4AB.toInt(), // error
                    0xFF690005.toInt(), // onError
                    0xFF93000A.toInt(), // errorContainer
                    0xFFFFDAD6.toInt(), // onErrorContainer
                ),
            "rainbow_light" to
                listOf(
                    0xFF285EA7.toInt(), // primary
                    0xFFFFFFFF.toInt(), // onPrimary
                    0xFFD6E3FF.toInt(), // primaryContainer
                    0xFF00468C.toInt(), // onPrimaryContainer
                    0xFF555F71.toInt(), // secondary
                    0xFFFFFFFF.toInt(), // onSecondary
                    0xFFD9E3F9.toInt(), // secondaryContainer
                    0xFF3E4758.toInt(), // onSecondaryContainer
                    0xFF6F5675.toInt(), // tertiary
                    0xFFFFFFFF.toInt(), // onTertiary
                    0xFFF9D8FD.toInt(), // tertiaryContainer
                    0xFF563E5C.toInt(), // onTertiaryContainer
                    0xFFF9F9F9.toInt(), // surface
                    0xFF1B1B1B.toInt(), // onSurface
                    0xFFE2E2E2.toInt(), // surfaceVariant
                    0xFF474747.toInt(), // onSurfaceVariant
                    0xFFFFFFFF.toInt(), // surfaceContainerLowest
                    0xFFF3F3F3.toInt(), // surfaceContainerLow
                    0xFFEEEEEE.toInt(), // surfaceContainer
                    0xFFE8E8E8.toInt(), // surfaceContainerHigh
                    0xFFE2E2E2.toInt(), // surfaceContainerHighest
                    0xFF777777.toInt(), // outline
                    0xFFC6C6C6.toInt(), // outlineVariant
                    0xFFBA1A1A.toInt(), // error
                    0xFFFFFFFF.toInt(), // onError
                    0xFFFFDAD6.toInt(), // errorContainer
                    0xFF93000A.toInt(), // onErrorContainer
                ),
            "rainbow_dark" to
                listOf(
                    0xFFA9C7FF.toInt(), // primary
                    0xFF003063.toInt(), // onPrimary
                    0xFF00468C.toInt(), // primaryContainer
                    0xFFD6E3FF.toInt(), // onPrimaryContainer
                    0xFFBDC7DC.toInt(), // secondary
                    0xFF283141.toInt(), // onSecondary
                    0xFF3E4758.toInt(), // secondaryContainer
                    0xFFD9E3F9.toInt(), // onSecondaryContainer
                    0xFFDCBCE1.toInt(), // tertiary
                    0xFF3F2845.toInt(), // onTertiary
                    0xFF563E5C.toInt(), // tertiaryContainer
                    0xFFF9D8FD.toInt(), // onTertiaryContainer
                    0xFF131313.toInt(), // surface
                    0xFFE2E2E2.toInt(), // onSurface
                    0xFF474747.toInt(), // surfaceVariant
                    0xFFC6C6C6.toInt(), // onSurfaceVariant
                    0xFF0E0E0E.toInt(), // surfaceContainerLowest
                    0xFF1B1B1B.toInt(), // surfaceContainerLow
                    0xFF1F1F1F.toInt(), // surfaceContainer
                    0xFF2A2A2A.toInt(), // surfaceContainerHigh
                    0xFF353535.toInt(), // surfaceContainerHighest
                    0xFF919191.toInt(), // outline
                    0xFF474747.toInt(), // outlineVariant
                    0xFFFFB4AB.toInt(), // error
                    0xFF690005.toInt(), // onError
                    0xFF93000A.toInt(), // errorContainer
                    0xFFFFDAD6.toInt(), // onErrorContainer
                ),
            "fruit_salad_light" to
                listOf(
                    0xFF006876.toInt(), // primary
                    0xFFFFFFFF.toInt(), // onPrimary
                    0xFFA1EFFF.toInt(), // primaryContainer
                    0xFF004E59.toInt(), // onPrimaryContainer
                    0xFF006876.toInt(), // secondary
                    0xFFFFFFFF.toInt(), // onSecondary
                    0xFFA1EFFF.toInt(), // secondaryContainer
                    0xFF004E59.toInt(), // onSecondaryContainer
                    0xFF405F90.toInt(), // tertiary
                    0xFFFFFFFF.toInt(), // onTertiary
                    0xFFD6E3FF.toInt(), // tertiaryContainer
                    0xFF264777.toInt(), // onTertiaryContainer
                    0xFFF9F9FF.toInt(), // surface
                    0xFF171C25.toInt(), // onSurface
                    0xFFD9E3F9.toInt(), // surfaceVariant
                    0xFF3E4758.toInt(), // onSurfaceVariant
                    0xFFFFFFFF.toInt(), // surfaceContainerLowest
                    0xFFF0F3FF.toInt(), // surfaceContainerLow
                    0xFFEAEEFA.toInt(), // surfaceContainer
                    0xFFE4E8F5.toInt(), // surfaceContainerHigh
                    0xFFDFE2EF.toInt(), // surfaceContainerHighest
                    0xFF6E778A.toInt(), // outline
                    0xFFBDC7DC.toInt(), // outlineVariant
                    0xFFBA1A1A.toInt(), // error
                    0xFFFFFFFF.toInt(), // onError
                    0xFFFFDAD6.toInt(), // errorContainer
                    0xFF93000A.toInt(), // onErrorContainer
                ),
            "fruit_salad_dark" to
                listOf(
                    0xFF51D7EF.toInt(), // primary
                    0xFF00363E.toInt(), // onPrimary
                    0xFF004E59.toInt(), // primaryContainer
                    0xFFA1EFFF.toInt(), // onPrimaryContainer
                    0xFF83D3E3.toInt(), // secondary
                    0xFF00363E.toInt(), // onSecondary
                    0xFF004E59.toInt(), // secondaryContainer
                    0xFFA1EFFF.toInt(), // onSecondaryContainer
                    0xFFA9C7FF.toInt(), // tertiary
                    0xFF08305F.toInt(), // onTertiary
                    0xFF264777.toInt(), // tertiaryContainer
                    0xFFD6E3FF.toInt(), // onTertiaryContainer
                    0xFF0F131C.toInt(), // surface
                    0xFFDFE2EF.toInt(), // onSurface
                    0xFF3E4758.toInt(), // surfaceVariant
                    0xFFBDC7DC.toInt(), // onSurfaceVariant
                    0xFF0A0E17.toInt(), // surfaceContainerLowest
                    0xFF171C25.toInt(), // surfaceContainerLow
                    0xFF1B2029.toInt(), // surfaceContainer
                    0xFF252A33.toInt(), // surfaceContainerHigh
                    0xFF30353E.toInt(), // surfaceContainerHighest
                    0xFF8891A5.toInt(), // outline
                    0xFF3E4758.toInt(), // outlineVariant
                    0xFFFFB4AB.toInt(), // error
                    0xFF690005.toInt(), // onError
                    0xFF93000A.toInt(), // errorContainer
                    0xFFFFDAD6.toInt(), // onErrorContainer
                ),
        )

    /** 把 [SeedPalette] 摊平成与 [ROLE_NAMES] 同序的列表。 */
    fun flatten(p: SeedPalette): List<Int> =
        listOf(
            p.primary,
            p.onPrimary,
            p.primaryContainer,
            p.onPrimaryContainer,
            p.secondary,
            p.onSecondary,
            p.secondaryContainer,
            p.onSecondaryContainer,
            p.tertiary,
            p.onTertiary,
            p.tertiaryContainer,
            p.onTertiaryContainer,
            p.surface,
            p.onSurface,
            p.surfaceVariant,
            p.onSurfaceVariant,
            p.surfaceContainerLowest,
            p.surfaceContainerLow,
            p.surfaceContainer,
            p.surfaceContainerHigh,
            p.surfaceContainerHighest,
            p.outline,
            p.outlineVariant,
            p.error,
            p.onError,
            p.errorContainer,
            p.onErrorContainer,
        )
}
