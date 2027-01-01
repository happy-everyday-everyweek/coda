package com.coda.mobileui.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.coda.mobileui.SettingRow
import com.coda.mobileui.SettingsData
import com.coda.mobileui.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * 外观页的模糊 / 玻璃设置行（#1105 / #1136）。
 *
 * `BlurPolicyTest` 守的是 SettingsStore 的策略（显式覆盖优先、跟随系统开关、强度钳制）；
 * 这里守的是**页面上真的有这些行**：分组标题、开关行的 key、强度三档单选与默认选中项，
 * 以及低版本（API < 31）整组隐藏。
 *
 * 行定义是纯数据，不需要 Compose/backdrop，JDK 17 下可直接跑。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsDataBlurRowsTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun rows(): List<SettingRow> = SettingsData.appearance(SettingsStore.get(context)).rows

    @Test
    fun `API 31 及以上外观页带模糊与玻璃分组`() {
        val rows = rows()
        val headers = rows.filterIsInstance<SettingRow.Header>().map { it.title }
        assertTrue("应有「模糊」分组标题，实际：$headers", headers.contains("模糊"))
        assertTrue("应有「玻璃」分组标题，实际：$headers", headers.contains("玻璃"))
        assertTrue("应有「模糊强度」分组标题，实际：$headers", headers.contains("模糊强度"))

        val toggles = rows.filterIsInstance<SettingRow.Toggle>()
        listOf(
            "卡片遮罩模糊" to SettingsStore.KEY_BLUR_SHEET_SCRIM,
            "顶栏模糊" to SettingsStore.KEY_BLUR_TOP_BAR,
            "底部栏模糊" to SettingsStore.KEY_BLUR_BOTTOM_BAR,
            "顶栏玻璃" to SettingsStore.KEY_GLASS_TOP_BAR,
            "底部栏玻璃" to SettingsStore.KEY_GLASS_BOTTOM_BAR,
        ).forEach { (title, key) ->
            val row = toggles.firstOrNull { it.key == key }
            assertTrue("外观页缺少「$title」开关（key=$key）", row != null)
            assertEquals("「$title」的标题与 key 对不上", title, row!!.title)
            // #1115：开关行不写解释性副标题。
            assertEquals("「$title」不应有解释性副标题", "", row.subtitle)
        }
        // key 必须是 SettingsStore 的常量，而不是手写字面量（改 key 要能同步）。
        listOf(
            SettingsStore.KEY_BLUR_SHEET_SCRIM,
            SettingsStore.KEY_BLUR_TOP_BAR,
            SettingsStore.KEY_BLUR_BOTTOM_BAR,
            SettingsStore.KEY_GLASS_TOP_BAR,
            SettingsStore.KEY_GLASS_BOTTOM_BAR,
        ).forEach { key ->
            assertTrue("开关 key 应沿用 #1105 的 $key", toggles.any { it.key == key })
        }
    }

    @Test
    fun `模糊强度三档单选沿用 blur_strength 下标 key`() {
        val store = SettingsStore.get(context)
        // 同一 Robolectric 沙箱里其它用例（BlurPolicyTest）会把强度写到边界值再还原成 0，
        // 这里先钉回默认档，断言才不依赖执行顺序。
        store.blurStrengthIndex = SettingsStore.DEFAULT_BLUR_STRENGTH_INDEX
        val rows = SettingsData.appearance(store).rows
        val radios = rows.filterIsInstance<SettingRow.Radio>().filter { it.key.startsWith("${SettingsStore.KEY_BLUR_STRENGTH}=") }
        assertEquals(
            "模糊强度应有 轻/标准/强 三档",
            SettingsStore.BLUR_STRENGTH_NAMES,
            radios.map { it.title },
        )
        assertEquals(
            "三档 key 为 blur_strength=0/1/2",
            listOf("blur_strength=0", "blur_strength=1", "blur_strength=2"),
            radios.map { it.key },
        )
        assertEquals(
            "默认选中「标准」档（DEFAULT_BLUR_STRENGTH_INDEX）",
            listOf(SettingsStore.DEFAULT_BLUR_STRENGTH_INDEX),
            radios.mapIndexedNotNull { index, row -> if (row.checked) index else null },
        )
        // 强度档位改了之后，选中项跟着走（行由 store 的当前值生成）。
        store.blurStrengthIndex = 2
        val after =
            SettingsData
                .appearance(store)
                .rows
                .filterIsInstance<SettingRow.Radio>()
                .filter { it.key.startsWith("${SettingsStore.KEY_BLUR_STRENGTH}=") }
        assertEquals(listOf("blur_strength=2"), after.filter { it.checked }.map { it.key })
        store.blurStrengthIndex = SettingsStore.DEFAULT_BLUR_STRENGTH_INDEX
    }

    /**
     * 低版本（API < 31）整组隐藏。
     *
     * 不能在单测里用 `@Config(sdk = [30])` 模拟：本机 Robolectric 只带 SDK 34/35 的
     * android-all（离线环境），换 SDK 会去联网下载 android-all 而卡住。这里改为守住
     * 两个短路点：SettingsData.blurRows 的可用性判断，以及 SettingsStore.blurSettingsAvailable
     * 的 SDK >= S 口径（BlurPolicyTest 已在 SDK 34 上验证可用分支）。
     */
    @Test
    fun `低版本整组隐藏的短路分支仍在`() {
        val data = mainSource("java/com/coda/mobileui/SettingsData.kt")
        val blurRows = bodyOf(data, "private fun blurRows(")
        assertTrue(
            "blurRows 必须在 blurSettingsAvailable() 为假时直接返回空数组",
            blurRows.contains("if (!store.blurSettingsAvailable()) return emptyArray()"),
        )
        // 行定义本身只在这条短路之后；短路没了低版本就会看到无效开关。
        assertTrue("模糊/玻璃行必须在短路之后构建", blurRows.indexOf("blurSettingsAvailable()") < blurRows.indexOf("SettingRow.Header(\"模糊\")"))
        val store = mainSource("java/com/coda/mobileui/SettingsStore.kt")
        assertTrue(
            "blurSettingsAvailable 必须按 SDK >= S（31）判定",
            Regex(
                """fun blurSettingsAvailable\(\): Boolean\s*=\s*android\.os\.Build\.VERSION\.SDK_INT\s*>=\s*android\.os\.Build\.VERSION_CODES\.S""",
            ).containsMatchIn(store),
        )
    }

    /** app/src/main 目录（从当前工作目录向上找）。 */
    private fun mainSource(relative: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, "app/src/main/$relative")
            if (candidate.isFile) return candidate.readText()
            dir = dir.parentFile
        }
        error("找不到 app/src/main/$relative")
    }

    /** 取某个函数体（花括号配平）。 */
    private fun bodyOf(
        text: String,
        signature: String,
    ): String {
        val start = text.indexOf(signature)
        require(start >= 0) { "找不到函数签名：$signature" }
        val open = text.indexOf('{', start)
        require(open >= 0) { "函数没有函数体：$signature" }
        var depth = 0
        for (i in open until text.length) {
            when (text[i]) {
                '{' -> {
                    depth++
                }

                '}' -> {
                    depth--
                    if (depth == 0) return text.substring(open, i + 1)
                }
            }
        }
        error("函数体没有闭合：$signature")
    }
}
