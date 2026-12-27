package com.coda.mobileui

import com.coda.palette.SeedPalette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import androidx.appcompat.R as AppCompatR
import com.google.android.material.R as MaterialR

/**
 * 有色角色的属性映射（路线 A）。
 *
 * `PaletteColors.getColor` 只在「有色角色 + 色板生效」时才覆盖主题属性，其余全部
 * 回落 `MaterialColors.getColor`。这里把 12 个有色角色逐个钉死，同时确认中性角色
 * 不会被误覆盖——覆盖错了会把整套中性色也画成种子色，那正是路线 A 明确不做的。
 */
class PaletteColorsRoleTest {
    /** 每个角色给一个互不相同的哨兵值，映射错位时一眼能看出来。 */
    private fun sample(): SeedPalette =
        SeedPalette(
            primary = 0x01000001,
            onPrimary = 0x01000002,
            primaryContainer = 0x01000003,
            onPrimaryContainer = 0x01000004,
            secondary = 0x01000005,
            onSecondary = 0x01000006,
            secondaryContainer = 0x01000007,
            onSecondaryContainer = 0x01000008,
            tertiary = 0x01000009,
            onTertiary = 0x0100000A,
            tertiaryContainer = 0x0100000B,
            onTertiaryContainer = 0x0100000C,
            surface = 0x0100000D,
            onSurface = 0x0100000E,
            surfaceVariant = 0x0100000F,
            onSurfaceVariant = 0x01000010,
            surfaceContainerLowest = 0x01000011,
            surfaceContainerLow = 0x01000012,
            surfaceContainer = 0x01000013,
            surfaceContainerHigh = 0x01000014,
            surfaceContainerHighest = 0x01000015,
            outline = 0x01000016,
            outlineVariant = 0x01000017,
            error = 0x01000018,
            onError = 0x01000019,
            errorContainer = 0x0100001A,
            onErrorContainer = 0x0100001B,
        )

    @Test
    fun mapsAllTwelveColoredRoles() {
        val p = sample()
        assertEquals(p.primary, PaletteColors.roleColor(AppCompatR.attr.colorPrimary, p))
        assertEquals(p.onPrimary, PaletteColors.roleColor(MaterialR.attr.colorOnPrimary, p))
        assertEquals(p.primaryContainer, PaletteColors.roleColor(MaterialR.attr.colorPrimaryContainer, p))
        assertEquals(p.onPrimaryContainer, PaletteColors.roleColor(MaterialR.attr.colorOnPrimaryContainer, p))
        assertEquals(p.secondary, PaletteColors.roleColor(MaterialR.attr.colorSecondary, p))
        assertEquals(p.onSecondary, PaletteColors.roleColor(MaterialR.attr.colorOnSecondary, p))
        assertEquals(p.secondaryContainer, PaletteColors.roleColor(MaterialR.attr.colorSecondaryContainer, p))
        assertEquals(p.onSecondaryContainer, PaletteColors.roleColor(MaterialR.attr.colorOnSecondaryContainer, p))
        assertEquals(p.tertiary, PaletteColors.roleColor(MaterialR.attr.colorTertiary, p))
        assertEquals(p.onTertiary, PaletteColors.roleColor(MaterialR.attr.colorOnTertiary, p))
        assertEquals(p.tertiaryContainer, PaletteColors.roleColor(MaterialR.attr.colorTertiaryContainer, p))
        assertEquals(p.onTertiaryContainer, PaletteColors.roleColor(MaterialR.attr.colorOnTertiaryContainer, p))
    }

    @Test
    fun neutralRolesStayOnThemeAttributes() {
        val p = sample()
        // 中性角色第一期保持静态（路线 A 的取舍）：不能在这里被种子色覆盖。
        assertNull(PaletteColors.roleColor(MaterialR.attr.colorSurface, p))
        assertNull(PaletteColors.roleColor(MaterialR.attr.colorOnSurface, p))
        assertNull(PaletteColors.roleColor(MaterialR.attr.colorSurfaceVariant, p))
        assertNull(PaletteColors.roleColor(MaterialR.attr.colorOnSurfaceVariant, p))
        assertNull(PaletteColors.roleColor(MaterialR.attr.colorOutline, p))
        assertNull(PaletteColors.roleColor(MaterialR.attr.colorOutlineVariant, p))
        assertNull(PaletteColors.roleColor(MaterialR.attr.colorSurfaceContainer, p))
        assertNull(PaletteColors.roleColor(MaterialR.attr.colorSurfaceContainerHigh, p))
        assertNull(PaletteColors.roleColor(MaterialR.attr.colorSurfaceContainerHighest, p))
    }

    @Test
    fun unrelatedAttributesAreNotMapped() {
        val p = sample()
        assertNull(PaletteColors.roleColor(android.R.attr.colorControlHighlight, p))
        assertNull(PaletteColors.roleColor(android.R.attr.colorBackground, p))
    }
}
