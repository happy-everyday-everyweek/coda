package com.coda.mobileui.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * OAuth 面板、Bot 页与目录选择器的 Compose 迁移守卫（#1136）。
 *
 * 这几处迁移的共同要求是「不再碰 View 层」：不 inflate 布局 XML、不 findViewById、
 * 不用旧 View 版 CodaSheet 构建卡片内容、不调用将被删除的 SettingsViewBuilder。
 * 这里直接读源码钉住这些约定；View 版代码一旦被复制回来就会在这里失败。
 *
 * 与 DirectoryPickerWritableGuardTest 同法：从 user.dir 逐级向上找仓库根目录。
 */
class OAuthBotComposeTest {
    private fun source(relative: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, relative)
            if (candidate.isFile) return candidate.readText()
            dir = dir.parentFile
        }
        error("找不到源文件：$relative")
    }

    private val main = "app/src/main/java/com/coda/mobileui/"

    private val migratedFiles =
        listOf(
            "OAuthSheet.kt",
            "OAuthAccountSheet.kt",
            "OAuthAccountsSheet.kt",
            "workspace/DirectoryPicker.kt",
            "ui/OAuthWidgets.kt",
            "ui/BotPageState.kt",
            "ui/ComposePages.kt",
        )

    @Test
    fun `迁移后的文件不再使用 View 层与布局 XML`() {
        val forbidden = listOf("findViewById", "LayoutInflater", "R.layout.", "R.id.")
        for (file in migratedFiles) {
            val text = source(main + file)
            for (token in forbidden) {
                assertFalse(
                    "$file 不应再出现 $token（#1136 迁移到 Compose 后应走状态与组合）",
                    text.contains(token),
                )
            }
        }
    }

    @Test
    fun `OAuth 面板与目录选择器都基于 ComposeCodaSheet`() {
        for (file in listOf("OAuthSheet.kt", "OAuthAccountSheet.kt", "OAuthAccountsSheet.kt", "workspace/DirectoryPicker.kt")) {
            val text = source(main + file)
            assertTrue(
                "$file 应通过 ComposeCodaSheet 承载卡片",
                text.contains("ComposeCodaSheet"),
            )
        }
    }

    @Test
    fun `OAuth 与目录选择器不再调用 SettingsViewBuilder`() {
        for (file in listOf("OAuthSheet.kt", "OAuthAccountSheet.kt", "OAuthAccountsSheet.kt", "workspace/DirectoryPicker.kt")) {
            assertFalse(
                "$file 不应再调用 SettingsViewBuilder（由 SettingsList 取代）",
                source(main + file).contains("SettingsViewBuilder"),
            )
        }
    }

    @Test
    fun `Compose 版 OAuth 面板保持对外入口签名`() {
        val text = source(main + "OAuthSheet.kt")
        assertTrue("缺少 attachTo(ComposeCodaSheet) 入口", text.contains("fun attachTo(target: ComposeCodaSheet)"))
        assertTrue("缺少 show() 入口", text.contains("fun show()"))
        // 旧 View 版卡片的过渡桥只允许以 CodaSheet 参数出现，不允许再 new 旧卡片。
        assertFalse(
            "不应再创建旧 View 版 CodaSheet",
            Regex("\\bCodaSheet\\s*\\(").containsMatchIn(text),
        )
    }

    @Test
    fun `目录选择器保留可写探测与 Compose 入口`() {
        val text = source(main + "workspace/DirectoryPicker.kt")
        assertTrue(
            "缺少 attachTo(ComposeCodaSheet, ...) 入口",
            Regex("fun attachTo\\(\\s*\\n\\s*into: ComposeCodaSheet,").containsMatchIn(text),
        )
        assertTrue("缺少 show(...) 入口", text.contains("fun show("))
    }

    @Test
    fun `Compose 版 CodaBotPage 保持 MainActivity 使用的签名`() {
        val text = source(main + "ui/ComposePages.kt")
        val signature =
            Regex(
                "fun CodaBotPage\\(\\s*\\n\\s*host: Activity,\\s*\\n" +
                    "\\s*onClose: \\(\\) -> Unit,\\s*\\n\\s*modifier: Modifier = Modifier,\\s*\\n\\)",
            )
        assertTrue("缺少 @Composable CodaBotPage(host, onClose, modifier) 签名", signature.containsMatchIn(text))
    }
}
