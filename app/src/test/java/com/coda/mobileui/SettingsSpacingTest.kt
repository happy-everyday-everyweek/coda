package com.coda.mobileui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #1103 设置页间距 / 对齐契约：
 * - 全局 gutter 16dp（content_padding_h = settings_card_margin = settings_card_text_inset）
 * - 标题左缘 = content_inset_total = 卡片外距 + 卡片内距 = 32dp
 * - 分组标题颜色 colorPrimary、上下 padding 走 4/8 梯度
 * - settings_card_gap 保持 3dp 不变
 */
class SettingsSpacingTest {
    private val root: File =
        listOf(File("."), File("app"), File("..")).firstOrNull { dir ->
            File(dir, "src/main/res/values/dimens.xml").isFile
        } ?: error("cannot locate app/src/main from ${File(".").absolutePath}")

    private fun main(path: String): File = File(root, "src/main/$path")

    private fun dimen(name: String): String {
        val text = main("res/values/dimens.xml").readText()
        val match = Regex("<dimen name=\"$name\">([^<]+)</dimen>").find(text)
        return match?.groupValues?.get(1) ?: error("dimen $name missing")
    }

    @Test
    fun gutterIs16dpAcrossTheBoard() {
        assertEquals("16dp", dimen("content_padding_h"))
        assertEquals("16dp", dimen("settings_card_margin"))
        assertEquals("16dp", dimen("settings_card_text_inset"))
    }

    @Test
    fun titleInsetEqualsCardMarginPlusCardTextInset() {
        assertEquals("32dp", dimen("content_inset_total"))
        assertEquals("3dp", dimen("settings_card_gap"))
        val dimensText = main("res/values/dimens.xml").readText()
        assertFalse("不应保留旧的 4dp 偏差说明", dimensText.contains("已知偏差"))
        assertFalse("不应保留旧的对齐待办说明", dimensText.contains("如需完全对齐"))
    }

    @Test
    fun groupHeaderUsesPrimaryAndFourEightGradient() {
        val header = main("res/layout/view_settings_header.xml").readText()
        assertTrue("分组标题应使用 colorPrimary", header.contains("android:textColor=\"?attr/colorPrimary\""))
        assertFalse(header.contains("?attr/colorOnSurfaceVariant"))
        assertTrue(header.contains("android:paddingTop=\"4dp\""))
        assertTrue(header.contains("android:paddingBottom=\"8dp\""))
        assertFalse("不应回退到 14/6dp", header.contains("14dp") || header.contains("6dp"))
    }

    @Test
    fun categoryIconAndGapUsedForGroupHeaderAlignment() {
        assertEquals("24dp", dimen("settings_category_icon"))
        assertEquals("16dp", dimen("settings_category_icon_gap"))
        val category = main("res/layout/view_settings_category.xml").readText()
        assertTrue(category.contains("android:layout_width=\"@dimen/settings_category_icon\""))
        assertTrue(category.contains("android:layout_marginStart=\"@dimen/settings_category_icon_gap\""))
    }

    @Test
    fun noStaleKnownDeviationCommentsLeft() {
        val header = main("res/layout/view_settings_header.xml").readText()
        val category = main("res/layout/view_settings_category.xml").readText()
        for (text in listOf(header, category, main("res/values/dimens.xml").readText())) {
            assertFalse(text.contains("已知偏差"))
            assertFalse(text.contains("如需完全对齐"))
        }
    }

    @Test
    fun settingsTitlesUseAlignedContentInset() {
        val home = main("res/layout/activity_settings.xml").readText()
        val detail = main("res/layout/activity_settings_detail.xml").readText()
        assertTrue(home.contains("android:paddingStart=\"@dimen/content_inset_total\""))
        assertTrue(home.contains("android:paddingEnd=\"@dimen/content_inset_total\""))
        assertTrue(detail.contains("android:paddingStart=\"@dimen/content_inset_total\""))
        assertTrue(detail.contains("android:paddingEnd=\"@dimen/content_inset_total\""))
        // 顶栏按钮同样走唯一 gutter，而不是各自再写一套数字。
        assertTrue(home.contains("android:paddingStart=\"@dimen/content_padding_h\""))
        assertTrue(home.contains("android:paddingEnd=\"@dimen/content_padding_h\""))
        assertTrue(detail.contains("android:paddingStart=\"@dimen/content_padding_h\""))
        assertTrue(detail.contains("android:paddingEnd=\"@dimen/content_padding_h\""))
    }
}
