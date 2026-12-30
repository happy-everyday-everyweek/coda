package com.coda.mobileui.ui

import android.content.Context
import android.util.TypedValue
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.dimensionResource
import androidx.core.content.ContextCompat
import com.coda.mobileui.PaletteColors
import com.coda.mobileui.R
import com.coda.palette.SeedPalette
import androidx.appcompat.R as AppCompatR
import com.google.android.material.R as MaterialR

/**
 * Coda 的 Compose 主题（#1136）。
 *
 * 颜色来源优先级与 View 时代保持一致：
 * 1. 种子色色板（`PaletteState.active` 与当前明暗一致时）→ 直接用生成的 27 个角色；
 * 2. 其余情况（静态色板、8 档预设主色、系统动态取色）→ 从 Activity 主题属性解析。
 *    系统动态取色由 `BaseActivity` 调 `DynamicColors.applyToActivityIfAvailable` 写进主题，
 *    预设主色由 `BaseActivity.setTheme(...)` 切主题，所以这里解析出来的就是生效值。
 *
 * 这样 `PaletteColors` 的「有色角色走代码侧收口」在 Compose 下自然延续，不需要 XML 资源。
 */
@Composable
@Suppress("FunctionName", "INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
fun CodaTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    // 种子色/配色风格变化由 BaseActivity 在 onCreate 中 activate 后 recreate() 触发新组合，
    // 因此这里以 (context, dark) 为键即可；若未来有非重建路径修改 PaletteState，需补修订号键。
    val scheme = remember(context, dark) { codaColorScheme(context, dark) }
    // Material 卡片、气泡和独立浮层与已有的显式圆角用同一套尺寸资源。
    val small = dimensionResource(R.dimen.corner_small)
    val card = dimensionResource(R.dimen.corner_card)
    val bubble = dimensionResource(R.dimen.corner_bubble)
    val panel = dimensionResource(R.dimen.corner_panel)
    val shapes =
        remember(small, card, bubble, panel) {
            Shapes(
                small = RoundedCornerShape(small),
                medium = RoundedCornerShape(card),
                large = RoundedCornerShape(bubble),
                extraLarge = RoundedCornerShape(panel),
            )
        }
    MaterialTheme(
        colorScheme = scheme,
        // 工具界面和可中断的面板用 Standard：空间阻尼 0.9，避免 Expressive 的明显回弹。
        motionScheme =
            androidx.compose.material3.MotionScheme
                .standard(),
        shapes = shapes,
        typography = CodaTypography,
        content = content,
    )
}

/**
 * Material3 1.4.0 的 MotionScheme、工厂和主题重载仍是 Kotlin internal。仅此主题边界
 * 访问它们；控件只拿公开的 FiniteAnimationSpec，不复制 spring 参数。升级 BOM 时复核。
 * spatial 用于几何变化，effects 用于颜色/透明度（临界阻尼）；拖动中直接更新，不走动画。
 */
@Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
internal object CodaMotion {
    @Composable
    fun <T> fastSpatialSpec(): FiniteAnimationSpec<T> = MaterialTheme.motionScheme.fastSpatialSpec()

    @Composable
    fun <T> defaultSpatialSpec(): FiniteAnimationSpec<T> = MaterialTheme.motionScheme.defaultSpatialSpec()

    @Composable
    fun <T> slowSpatialSpec(): FiniteAnimationSpec<T> = MaterialTheme.motionScheme.slowSpatialSpec()

    @Composable
    fun <T> fastEffectsSpec(): FiniteAnimationSpec<T> = MaterialTheme.motionScheme.fastEffectsSpec()

    @Composable
    fun <T> defaultEffectsSpec(): FiniteAnimationSpec<T> = MaterialTheme.motionScheme.defaultEffectsSpec()

    @Composable
    fun <T> slowEffectsSpec(): FiniteAnimationSpec<T> = MaterialTheme.motionScheme.slowEffectsSpec()
}

/** 与系统默认一致的字体阶梯；字号缩放由 Compose 的 fontScale 统一处理。 */
val CodaTypography: Typography = Typography()

/**
 * 当前生效的 Material3 配色方案。
 *
 * 公开给测试（`ThemeTest`）直接断言角色映射，不依赖 Composable 运行时。
 */
fun codaColorScheme(
    context: Context,
    dark: Boolean,
): androidx.compose.material3.ColorScheme {
    val palette = PaletteColors.activePalette(context)
    if (palette != null) return paletteColorScheme(context, palette)
    val fallback = if (dark) DarkFallbacks else LightFallbacks

    fun attr(
        attr: Int,
        key: String,
    ): Color = attrColor(context, attr, fallback.getValue(key))

    return androidx.compose.material3.ColorScheme(
        primary = attr(AppCompatR.attr.colorPrimary, "primary"),
        onPrimary = attr(MaterialR.attr.colorOnPrimary, "onPrimary"),
        primaryContainer = attr(MaterialR.attr.colorPrimaryContainer, "primaryContainer"),
        onPrimaryContainer = attr(MaterialR.attr.colorOnPrimaryContainer, "onPrimaryContainer"),
        inversePrimary = attr(MaterialR.attr.colorPrimaryInverse, "inversePrimary"),
        secondary = attr(MaterialR.attr.colorSecondary, "secondary"),
        onSecondary = attr(MaterialR.attr.colorOnSecondary, "onSecondary"),
        secondaryContainer = attr(MaterialR.attr.colorSecondaryContainer, "secondaryContainer"),
        onSecondaryContainer = attr(MaterialR.attr.colorOnSecondaryContainer, "onSecondaryContainer"),
        tertiary = attr(MaterialR.attr.colorTertiary, "tertiary"),
        onTertiary = attr(MaterialR.attr.colorOnTertiary, "onTertiary"),
        tertiaryContainer = attr(MaterialR.attr.colorTertiaryContainer, "tertiaryContainer"),
        onTertiaryContainer = attr(MaterialR.attr.colorOnTertiaryContainer, "onTertiaryContainer"),
        background = attr(MaterialR.attr.colorSurface, "surface"),
        onBackground = attr(MaterialR.attr.colorOnSurface, "onSurface"),
        surface = attr(MaterialR.attr.colorSurface, "surface"),
        onSurface = attr(MaterialR.attr.colorOnSurface, "onSurface"),
        surfaceVariant = attr(MaterialR.attr.colorSurfaceVariant, "surfaceVariant"),
        onSurfaceVariant = attr(MaterialR.attr.colorOnSurfaceVariant, "onSurfaceVariant"),
        surfaceTint = attr(AppCompatR.attr.colorPrimary, "primary"),
        inverseSurface = attr(MaterialR.attr.colorSurfaceInverse, "inverseSurface"),
        inverseOnSurface = attr(MaterialR.attr.colorOnSurfaceInverse, "inverseOnSurface"),
        error = attr(AppCompatR.attr.colorError, "error"),
        onError = attr(MaterialR.attr.colorOnError, "onError"),
        errorContainer = attr(MaterialR.attr.colorErrorContainer, "errorContainer"),
        onErrorContainer = attr(MaterialR.attr.colorOnErrorContainer, "onErrorContainer"),
        outline = attr(MaterialR.attr.colorOutline, "outline"),
        outlineVariant = attr(MaterialR.attr.colorOutlineVariant, "outlineVariant"),
        scrim = Color.Black,
        surfaceBright = attr(MaterialR.attr.colorSurfaceBright, "surfaceBright"),
        surfaceDim = attr(MaterialR.attr.colorSurfaceDim, "surfaceDim"),
        surfaceContainer = attr(MaterialR.attr.colorSurfaceContainer, "surfaceContainer"),
        surfaceContainerHigh = attr(MaterialR.attr.colorSurfaceContainerHigh, "surfaceContainerHigh"),
        surfaceContainerHighest = attr(MaterialR.attr.colorSurfaceContainerHighest, "surfaceContainerHighest"),
        surfaceContainerLow = attr(MaterialR.attr.colorSurfaceContainerLow, "surfaceContainerLow"),
        surfaceContainerLowest = attr(MaterialR.attr.colorSurfaceContainerLowest, "surfaceContainerLowest"),
    )
}

/** 种子色色板：27 个角色全部直接取生成值（有色角色不再回落主题属性）。 */
private fun paletteColorScheme(
    context: Context,
    palette: SeedPalette,
): androidx.compose.material3.ColorScheme {
    val dark = PaletteColors.isDark(context)
    val fallback = if (dark) DarkFallbacks else LightFallbacks
    return androidx.compose.material3.ColorScheme(
        primary = Color(palette.primary),
        onPrimary = Color(palette.onPrimary),
        primaryContainer = Color(palette.primaryContainer),
        onPrimaryContainer = Color(palette.onPrimaryContainer),
        inversePrimary = attrColor(context, MaterialR.attr.colorPrimaryInverse, fallback.getValue("inversePrimary")),
        secondary = Color(palette.secondary),
        onSecondary = Color(palette.onSecondary),
        secondaryContainer = Color(palette.secondaryContainer),
        onSecondaryContainer = Color(palette.onSecondaryContainer),
        tertiary = Color(palette.tertiary),
        onTertiary = Color(palette.onTertiary),
        tertiaryContainer = Color(palette.tertiaryContainer),
        onTertiaryContainer = Color(palette.onTertiaryContainer),
        background = Color(palette.surface),
        onBackground = Color(palette.onSurface),
        surface = Color(palette.surface),
        onSurface = Color(palette.onSurface),
        surfaceVariant = Color(palette.surfaceVariant),
        onSurfaceVariant = Color(palette.onSurfaceVariant),
        surfaceTint = Color(palette.primary),
        inverseSurface = attrColor(context, MaterialR.attr.colorSurfaceInverse, fallback.getValue("inverseSurface")),
        inverseOnSurface = attrColor(context, MaterialR.attr.colorOnSurfaceInverse, fallback.getValue("inverseOnSurface")),
        error = Color(palette.error),
        onError = Color(palette.onError),
        errorContainer = Color(palette.errorContainer),
        onErrorContainer = Color(palette.onErrorContainer),
        outline = Color(palette.outline),
        outlineVariant = Color(palette.outlineVariant),
        scrim = Color.Black,
        // 种子色没有 bright/dim，取同一色板的两端，避免亮/暗表面反而落在容器层级中间。
        surfaceBright = Color(if (dark) palette.surfaceContainerHighest else palette.surface),
        surfaceDim = Color(if (dark) palette.surface else palette.surfaceContainerHighest),
        surfaceContainer = Color(palette.surfaceContainer),
        surfaceContainerHigh = Color(palette.surfaceContainerHigh),
        surfaceContainerHighest = Color(palette.surfaceContainerHighest),
        surfaceContainerLow = Color(palette.surfaceContainerLow),
        surfaceContainerLowest = Color(palette.surfaceContainerLowest),
    )
}

/** 从当前 Activity 主题解析颜色属性；解析不到时用回退值。 */
internal fun attrColor(
    context: Context,
    attr: Int,
    fallback: Int,
): Color {
    val tv = TypedValue()
    if (context.theme.resolveAttribute(attr, tv, true)) {
        val argb =
            when {
                tv.resourceId != 0 -> {
                    runCatching { ContextCompat.getColor(context, tv.resourceId) }.getOrNull()
                }

                tv.type in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT -> {
                    tv.data
                }

                else -> {
                    null
                }
            }
        if (argb != null) return Color(argb)
    }
    return Color(fallback)
}

/** 当前配置是否深色（与 `PaletteColors.isDark` 同口径）。 */
internal fun isDarkConfiguration(context: Context): Boolean = PaletteColors.isDark(context)

/** 主题属性解析失败时的兜底（与 values/colors.xml 的静态色板一致）。 */
private val LightFallbacks: Map<String, Int> =
    mapOf(
        "primary" to 0xFF1B1B1B.toInt(),
        "onPrimary" to 0xFFFFFFFF.toInt(),
        "primaryContainer" to 0xFFE4E4E4.toInt(),
        "onPrimaryContainer" to 0xFF1B1B1B.toInt(),
        "inversePrimary" to 0xFFC6C6C6.toInt(),
        "secondary" to 0xFF4A4A4A.toInt(),
        "onSecondary" to 0xFFFFFFFF.toInt(),
        "secondaryContainer" to 0xFFE4E4E4.toInt(),
        "onSecondaryContainer" to 0xFF1B1B1B.toInt(),
        "tertiary" to 0xFF4A4A4A.toInt(),
        "onTertiary" to 0xFFFFFFFF.toInt(),
        "tertiaryContainer" to 0xFFE4E4E4.toInt(),
        "onTertiaryContainer" to 0xFF1B1B1B.toInt(),
        "surface" to 0xFFFAFAFA.toInt(),
        "onSurface" to 0xFF1B1B1B.toInt(),
        "surfaceVariant" to 0xFFEBEBEB.toInt(),
        "onSurfaceVariant" to 0xFF4A4A4A.toInt(),
        "surfaceContainerLowest" to 0xFFFFFFFF.toInt(),
        "surfaceContainerLow" to 0xFFF2F2F2.toInt(),
        "surfaceContainer" to 0xFFEDEDED.toInt(),
        "surfaceContainerHigh" to 0xFFE8E8E8.toInt(),
        "surfaceContainerHighest" to 0xFFE2E2E2.toInt(),
        "surfaceBright" to 0xFFFAFAFA.toInt(),
        "surfaceDim" to 0xFFE2E2E2.toInt(),
        "outline" to 0xFF797979.toInt(),
        "outlineVariant" to 0xFFCACACA.toInt(),
        "error" to 0xFFB3261E.toInt(),
        "onError" to 0xFFFFFFFF.toInt(),
        "errorContainer" to 0xFFF9DEDC.toInt(),
        "onErrorContainer" to 0xFF410E0B.toInt(),
        "inverseSurface" to 0xFF303030.toInt(),
        "inverseOnSurface" to 0xFFF1F1F1.toInt(),
    )

private val DarkFallbacks: Map<String, Int> =
    mapOf(
        "primary" to 0xFFE4E4E4.toInt(),
        "onPrimary" to 0xFF1B1B1B.toInt(),
        "primaryContainer" to 0xFF4A4A4A.toInt(),
        "onPrimaryContainer" to 0xFFE4E4E4.toInt(),
        "inversePrimary" to 0xFF4A4A4A.toInt(),
        "secondary" to 0xFFC6C6C6.toInt(),
        "onSecondary" to 0xFF1B1B1B.toInt(),
        "secondaryContainer" to 0xFF4A4A4A.toInt(),
        "onSecondaryContainer" to 0xFFE4E4E4.toInt(),
        "tertiary" to 0xFFC6C6C6.toInt(),
        "onTertiary" to 0xFF1B1B1B.toInt(),
        "tertiaryContainer" to 0xFF4A4A4A.toInt(),
        "onTertiaryContainer" to 0xFFE4E4E4.toInt(),
        "surface" to 0xFF131313.toInt(),
        "onSurface" to 0xFFE4E4E4.toInt(),
        "surfaceVariant" to 0xFF303030.toInt(),
        "onSurfaceVariant" to 0xFFC6C6C6.toInt(),
        "surfaceContainerLowest" to 0xFF0E0E0E.toInt(),
        "surfaceContainerLow" to 0xFF1B1B1B.toInt(),
        "surfaceContainer" to 0xFF202020.toInt(),
        "surfaceContainerHigh" to 0xFF282828.toInt(),
        "surfaceContainerHighest" to 0xFF303030.toInt(),
        "surfaceBright" to 0xFF3A3A3A.toInt(),
        "surfaceDim" to 0xFF131313.toInt(),
        "outline" to 0xFF9A9A9A.toInt(),
        "outlineVariant" to 0xFF4A4A4A.toInt(),
        "error" to 0xFFF2B8B5.toInt(),
        "onError" to 0xFF601410.toInt(),
        "errorContainer" to 0xFF8C1D18.toInt(),
        "onErrorContainer" to 0xFFF9DEDC.toInt(),
        "inverseSurface" to 0xFFE4E4E4.toInt(),
        "inverseOnSurface" to 0xFF303030.toInt(),
    )
