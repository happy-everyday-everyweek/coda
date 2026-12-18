package com.coda.palette

/**
 * 一套完整 MD3 色板：种子色经某个 [PaletteStyle] 映射后的 27 个角色色值。
 *
 * 除 tertiary 系列外的 23 个字段（字段 1–8、13–27）与 `res/values/colors.xml` 里的
 * 23 个 `md3_*` 资源一一对应（顺序也一致）；tertiary 系列落在字段 9–12，没有对应资源。
 * 这样「生成结果」和「静态色板」可以直接逐项对照，不会出现某个角色两边对不上的情况。
 * tertiary 系列在 `colors.xml` 里没有对应资源，但色板预览的三段弧要画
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
