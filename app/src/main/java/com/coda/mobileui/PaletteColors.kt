package com.coda.mobileui

import android.content.Context
import android.content.res.Configuration
import android.view.View
import com.coda.palette.SeedPalette
import com.google.android.material.color.MaterialColors
import androidx.appcompat.R as AppCompatR
import com.google.android.material.R as MaterialR

/**
 * 取色入口（路线 A：有色角色走代码侧收口）。
 *
 * 背景：`?attr/colorPrimary` 的解析在 AssetManager（native）里，运行期改不了；
 * minSdk 26 又拿不到 `ResourcesLoader`。所以「任意种子色」只能把**有色角色**
 * 从主题属性搬到代码层——各处原本调 `MaterialColors.getColor` 的地方改调这里：
 *
 * 1. 命中当前生效的种子色色板（[PaletteState.active]）→ 返回生成出来的色值；
 * 2. 否则（静态预设、系统动态取色、中性角色、色板还没算好）→ 原样回落
 *    `MaterialColors.getColor`，行为与改造前完全一致。
 *
 * 只覆盖**有色角色**（primary / secondary / tertiary 及其 on* / *Container 共 12 个）。
 * 中性角色（surface / onSurface / outline 等）继续走主题属性，这是第一期路线 A 的
 * 明确取舍：那 75 处 XML 里的 `?attr/color*` 保持静态，改动量才收得住。
 */
object PaletteColors {
    /** 与 `MaterialColors.getColor(View, int, int)` 同签名。 */
    fun getColor(
        view: View,
        attr: Int,
        fallback: Int,
    ): Int {
        val palette = paletteFor(view.context) ?: return MaterialColors.getColor(view, attr, fallback)
        return roleColor(attr, palette) ?: MaterialColors.getColor(view, attr, fallback)
    }

    /** 与 `MaterialColors.getColor(View, int)` 同签名（无默认值版本）。 */
    fun getColor(
        view: View,
        attr: Int,
    ): Int {
        val palette = paletteFor(view.context) ?: return MaterialColors.getColor(view, attr)
        return roleColor(attr, palette) ?: MaterialColors.getColor(view, attr)
    }

    /** 与 `MaterialColors.getColor(Context, int, int)` 同签名。 */
    fun getColor(
        context: Context,
        attr: Int,
        fallback: Int,
    ): Int {
        val palette = paletteFor(context) ?: return MaterialColors.getColor(context, attr, fallback)
        return roleColor(attr, palette) ?: MaterialColors.getColor(context, attr, fallback)
    }

    /**
     * 当前生效且与这个 Context 明暗一致的色板；没有则返回 null。
     *
     * 给需要直接取某个角色的地方用（例如 XML 里那几处有色角色引用改到代码里设置时）。
     */
    fun activePalette(context: Context): SeedPalette? = paletteFor(context)

    /**
     * 只查种子色色板：命中返回角色色值，未命中（没激活色板 / 不是有色角色）返回 null。
     *
     * 给那些绕过 `MaterialColors.getColor`、自己解析主题属性的私有 helper 用
     * （`MainActivity.attrColor` / `ProgressLogView.themeColor` / `PetBar.resolveColor`）。
     */
    fun resolve(
        context: Context,
        attr: Int,
    ): Int? {
        val palette = paletteFor(context) ?: return null
        return roleColor(attr, palette)
    }

    /**
     * 当前生效的色板，且必须与这个 Context 的明暗一致。
     *
     * 明暗校验不能省：色板是按 `isDark` 生成的两套，跨配置切换（系统切深浅色）时
     * 旧的 active 还留在内存里，直接用会把浅色角色画到深色页面上。
     */
    private fun paletteFor(context: Context): SeedPalette? {
        val entry = PaletteState.active() ?: return null
        return if (entry.key.isDark == isDark(context)) entry.palette else null
    }

    /** 当前配置是否深色（与资源系统解析 `values-night` 的口径一致）。 */
    private fun isDark(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    /**
     * 属性 → 色板角色。中性角色与其它属性返回 null（交给主题属性）。
     *
     * 注意 `colorPrimary` 来自 appcompat，`colorOnPrimary` / `colorPrimaryContainer` 等
     * 来自 material —— 两个库的 attr 资源 id 不同，所以这里两边都要写。
     */
    internal fun roleColor(
        attr: Int,
        palette: SeedPalette,
    ): Int? =
        when (attr) {
            AppCompatR.attr.colorPrimary -> palette.primary
            MaterialR.attr.colorOnPrimary -> palette.onPrimary
            MaterialR.attr.colorPrimaryContainer -> palette.primaryContainer
            MaterialR.attr.colorOnPrimaryContainer -> palette.onPrimaryContainer
            MaterialR.attr.colorSecondary -> palette.secondary
            MaterialR.attr.colorOnSecondary -> palette.onSecondary
            MaterialR.attr.colorSecondaryContainer -> palette.secondaryContainer
            MaterialR.attr.colorOnSecondaryContainer -> palette.onSecondaryContainer
            MaterialR.attr.colorTertiary -> palette.tertiary
            MaterialR.attr.colorOnTertiary -> palette.onTertiary
            MaterialR.attr.colorTertiaryContainer -> palette.tertiaryContainer
            MaterialR.attr.colorOnTertiaryContainer -> palette.onTertiaryContainer
            else -> null
        }
}
