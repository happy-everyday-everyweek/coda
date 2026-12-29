package com.coda.mobileui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 设置页间距 / 对齐契约（#1103 / #1136）：
 * - 全局 gutter 16dp（content_padding_h = settings_card_margin = settings_card_text_inset）
 * - 标题左缘 = content_inset_total = 卡片外距 + 卡片内距 = 32dp
 * - 分组标题颜色 colorPrimary、上下 padding 走 4/8 梯度
 * - settings_card_gap 保持 3dp 不变
 *
 * 迁移到 Compose 之后版式不再由 `res/layout/view_settings_*.xml` 描述，而是落在
 * `ui/SettingsList.kt` 的 `SettingsSpacing` 常量与 values/dimens.xml 里。这里同时守住两边：
 * - dimens.xml 仍是资源侧的唯一来源（其它页面/主题仍可能引用）；
 * - SettingsSpacing 的每个常量必须与 dimens.xml 的对应值逐项相等，改一边忘另一边会立刻失败；
 * - 旧版式 XML 已全部删除，不能再回到 XML 定义间距。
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

    /** SettingsList.kt 源码（注释不参与常量断言；说明文字里会提到旧 XML 名字）。 */
    private val settingsList: String by lazy {
        main("java/com/coda/mobileui/ui/SettingsList.kt").readText()
    }

    /** 去掉行注释与块注释，只留代码与字符串字面量。 */
    private fun code(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        var inString = false
        while (i < text.length) {
            val c = text[i]
            val next = text.getOrNull(i + 1)
            if (inString) {
                out.append(c)
                if (c == '\\' && i + 1 < text.length) {
                    out.append(text[i + 1])
                    i += 2
                    continue
                }
                if (c == '"') inString = false
                i++
                continue
            }
            when {
                c == '"' -> {
                    inString = true
                    out.append(c)
                    i++
                }

                c == '/' && next == '/' -> {
                    while (i < text.length && text[i] != '\n') i++
                }

                c == '/' && next == '*' -> {
                    val end = text.indexOf("*/", i + 2)
                    i = if (end < 0) text.length else end + 2
                }

                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    /** SettingsSpacing 对象体（花括号配平），已去注释。 */
    private val spacingBlock: String by lazy {
        val body = code(settingsList)
        val start = body.indexOf("object SettingsSpacing")
        assertTrue("SettingsList.kt 里找不到 SettingsSpacing", start >= 0)
        val open = body.indexOf('{', start)
        assertTrue("SettingsSpacing 没有对象体", open >= 0)
        var depth = 0
        for (i in open until body.length) {
            when (body[i]) {
                '{' -> {
                    depth++
                }

                '}' -> {
                    depth--
                    if (depth == 0) return@lazy body.substring(open, i + 1)
                }
            }
        }
        error("SettingsSpacing 对象体没有闭合")
    }

    /** 读取 `val <name>: Dp = <value>.dp` 的数值文本（如 "16.dp" 写成 "16dp"）。 */
    private fun spacing(name: String): String {
        val match =
            Regex("""val\s+$name\s*:\s*Dp\s*=\s*([0-9]+(?:\.[0-9]+)?)\.dp""")
                .find(spacingBlock)
                ?: error("SettingsSpacing 缺少 $name")
        return "${match.groupValues[1]}dp"
    }

    /** SettingsSpacing 的常量必须与 dimens.xml 同名项逐项相等（契约两侧不漂移）。 */
    private fun assertMatchesDimen(
        constant: String,
        dimenName: String,
    ) {
        assertEquals("SettingsSpacing.$constant 应对齐 dimens.xml 的 $dimenName", dimen(dimenName), spacing(constant))
    }

    @Test
    fun gutterIs16dpAcrossTheBoard() {
        assertEquals("16dp", dimen("content_padding_h"))
        assertEquals("16dp", dimen("settings_card_margin"))
        assertEquals("16dp", dimen("settings_card_text_inset"))
        assertMatchesDimen("CardMargin", "settings_card_margin")
        assertMatchesDimen("CardTextInset", "settings_card_text_inset")
    }

    @Test
    fun titleInsetEqualsCardMarginPlusCardTextInset() {
        assertEquals("32dp", dimen("content_inset_total"))
        assertEquals("3dp", dimen("settings_card_gap"))
        val dimensText = main("res/values/dimens.xml").readText()
        assertFalse("不应保留旧的 4dp 偏差说明", dimensText.contains("已知偏差"))
        assertFalse("不应保留旧的对齐待办说明", dimensText.contains("如需完全对齐"))
        // 标题缩进 = 卡片外距 + 卡片内距（+ 分类图标位），而不是另写一个数字。
        val code = code(settingsList)
        assertTrue(
            "分组标题缩进必须由 CardMargin + CardTextInset 叠出来",
            Regex("""val\s+headerInset\s*=\s*cardInset\s*\+\s*SettingsSpacing\.CardTextInset""").containsMatchIn(code),
        )
        // 卡片圆角与行间断缝沿用 dimens 的别名档位。
        assertEquals("@dimen/corner_card", dimen("settings_card_corner"))
        assertEquals("16dp", dimen("corner_card"))
        assertMatchesDimen("CardCorner", "corner_card")
        assertMatchesDimen("CardGap", "settings_card_gap")
    }

    @Test
    fun groupHeaderUsesPrimaryAndFourEightGradient() {
        // 分组标题的视觉契约：colorPrimary + 上 4dp / 下 8dp。旧 view_settings_header.xml 已删，
        // 现在的唯一实现是 SettingsList.kt 里的 Header 分支。
        val code = code(settingsList)
        val start = code.indexOf("if (row is SettingRow.Header)")
        assertTrue("SettingsList.kt 里找不到分组标题分支", start >= 0)
        val end = code.indexOf("return@forEachIndexed", start)
        assertTrue("分组标题分支没有收尾", end > start)
        val block = code.substring(start, end)
        assertTrue("分组标题应使用 MaterialTheme.colorScheme.primary", block.contains("MaterialTheme.colorScheme.primary"))
        assertFalse("不应回退到 onSurfaceVariant", block.contains("onSurfaceVariant"))
        assertTrue("标题上留白走 HeaderPaddingTop", block.contains("SettingsSpacing.HeaderPaddingTop"))
        assertTrue("标题下留白走 HeaderPaddingBottom", block.contains("SettingsSpacing.HeaderPaddingBottom"))
        assertEquals("4dp", spacing("HeaderPaddingTop"))
        assertEquals("8dp", spacing("HeaderPaddingBottom"))
        // 旧的 14/6dp 梯度不应回到代码里。
        assertTrue("不应回退到 14dp 上留白", spacing("HeaderPaddingTop") != "14dp")
        assertTrue("不应回退到 6dp 下留白", spacing("HeaderPaddingBottom") != "6dp")
    }

    @Test
    fun categoryIconAndGapUsedForGroupHeaderAlignment() {
        assertEquals("24dp", dimen("settings_category_icon"))
        assertEquals("16dp", dimen("settings_category_icon_gap"))
        assertMatchesDimen("CategoryIcon", "settings_category_icon")
        assertMatchesDimen("CategoryIconGap", "settings_category_icon_gap")
        val code = code(settingsList)
        // 分类行：行首 24dp 图标 + 16dp 间隔 + 文字列。
        assertTrue("分类行图标应取 SettingsSpacing.CategoryIcon", code.contains("Modifier.size(SettingsSpacing.CategoryIcon)"))
        assertTrue("图标与文字列之间应留 CategoryIconGap", code.contains("Spacer(Modifier.width(SettingsSpacing.CategoryIconGap))"))
        // 分组标题缩进对带图标的分类首行要补上图标位（24 + 16），才对到分类文字左缘。
        assertTrue(
            "带图标的分类首行要按 CategoryIcon + CategoryIconGap 对齐标题缩进",
            code.contains("SettingsSpacing.CategoryIcon + SettingsSpacing.CategoryIconGap"),
        )
    }

    @Test
    fun noStaleKnownDeviationCommentsLeft() {
        val code = code(settingsList)
        val entire = settingsList
        for (text in listOf(code, main("res/values/dimens.xml").readText(), entire)) {
            assertFalse(text.contains("已知偏差"))
            assertFalse(text.contains("如需完全对齐"))
        }
        // 设置页的布局 XML 已随迁移删除：间距只允许留在 SettingsList.kt + dimens.xml。
        val layoutDir = main("res/layout")
        val xmls = layoutDir.listFiles { file -> file.extension == "xml" } ?: emptyArray()
        assertTrue("res/layout 下不应再有布局 XML，实际：${xmls.map { it.name }}", xmls.isEmpty())
        assertFalse("SettingsList.kt 里不应再有 R.layout 引用", code(settingsList).contains("R.layout."))
    }

    @Test
    fun settingsTitlesUseAlignedContentInset() {
        // 旧 activity_settings.xml / activity_settings_detail.xml 的 paddingStart/End 契约，
        // 迁移后落在两个 Compose 页面里：标题左右 32dp（= content_inset_total），
        // 顶栏按钮的水平内距 16dp（= content_padding_h），列表本身不再另加水平缩进。
        val home = main("java/com/coda/mobileui/SettingsActivity.kt").readText()
        val detail = main("java/com/coda/mobileui/SettingsDetailActivity.kt").readText()
        assertTrue("设置首页应走 setCodaContent", home.contains("setCodaContent"))
        assertTrue("设置详情页应走 setCodaContent", detail.contains("setCodaContent"))
        for ((name, text) in listOf("SettingsActivity.kt" to home, "SettingsDetailActivity.kt" to detail)) {
            val code = code(text)
            assertTrue("$name 的页面标题应保持 32dp 的左右缩进（content_inset_total）", code.contains(".padding(horizontal = 32.dp)"))
            assertTrue("$name 的顶栏应保持 16dp 的左右内距（content_padding_h）", code.contains(".padding(horizontal = 16.dp)"))
            // 标题 32dp = 卡片外距 16 + 卡片内距 16：与 SettingsList 的行文字左缘同一条竖线。
            assertEquals("32dp", dimen("content_inset_total"))
            assertEquals("16dp", dimen("content_padding_h"))
        }
        // 列表不再自己加页面级水平缩进：对齐由 SettingsList 的卡片外距（16）+ 卡片内距（16）负责，
        // 否则「页面 padding + 卡片 margin」双重缩进会把行文字推到 48dp。
        val list = code(settingsList)
        assertTrue("SettingsList 必须有卡片外距常量", list.contains("SettingsSpacing.CardMargin"))
        assertTrue(
            "SettingsList 的默认水平内距必须回落到 CardMargin",
            Regex("""cardInset\s*=\s*horizontalInset\s*\?:\s*SettingsSpacing\.CardMargin""").containsMatchIn(list),
        )
        // 宿主在 CodaSheet 里传 0（sheet 内容区已有 16dp 留白），卡片内文字仍落在 32dp。
        val sheetCaller = code(detail)
        assertTrue("CodaSheet 里的设置列表应显式传 horizontalInset = 0.dp", sheetCaller.contains("horizontalInset = 0.dp"))
    }

    @Test
    fun rowMinHeightsAndTextInsetsMatchDimens() {
        assertEquals("56dp", dimen("settings_row_min_height_single"))
        assertEquals("72dp", dimen("settings_row_min_height_two_line"))
        assertEquals("48dp", dimen("touch_min"))
        val contract = main("java/com/coda/mobileui/SettingsContract.kt").readText()
        assertTrue("单行最小高应保持 56dp", contract.contains("SINGLE_LINE_DP = 56f"))
        assertTrue("双行最小高应保持 72dp", contract.contains("TWO_LINE_DP = 72f"))
        assertTrue("最小高下限应保持 48dp", contract.contains("FLOOR_DP = 48f"))
        // 文本列上下 12dp、副标题间隔 2dp、尾部控件间隔 16dp 都在 SettingsSpacing 里。
        assertEquals("12dp", spacing("TextVertical"))
        assertEquals("2dp", spacing("TextGap"))
        assertEquals("16dp", spacing("TrailingGap"))
    }
}
