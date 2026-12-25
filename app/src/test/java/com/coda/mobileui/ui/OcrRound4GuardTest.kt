package com.coda.mobileui.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * OCR 第 4 轮（run 51792775928，head 18a81f53，partial 24/51、27 文件 provider 失败）
 * 真实 finding 的源码守卫（#1136）。只读源码，不依赖 Android 运行时。
 */
class OcrRound4GuardTest {
    private fun source(relative: String): String? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, relative)
            if (candidate.isFile) return candidate.readText()
            dir = dir.parentFile
        }
        return null
    }

    private fun codeOf(text: String): String =
        text
            .lines()
            .filterNot {
                val t = it.trim()
                t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
            }.joinToString("\n")

    private fun require(relative: String): String {
        val src = source(relative)
        assumeTrue("source not found: $relative", src != null)
        return codeOf(src!!)
    }

    @Test
    fun imeCommitKeepsCtrlAltModifierSemantics() {
        val code = require("app/src/main/java/com/coda/mobileui/workspace/TerminalPage.kt")
        assertTrue("IME 提交要走 commitImeText", code.contains("commitImeText(inserted)"))
        val start = code.indexOf("private fun commitImeText(")
        assertTrue(start >= 0)
        val block = code.substring(start, minOf(code.length, start + 1200))
        assertTrue("单字符要按 Ctrl 映射控制码", block.contains("if (hadCtrl) controlCode(body[0]) else body[0]"))
        assertTrue("控制码/ESC 直发会话，不进本地回显", block.contains("writeRaw(if (hadAlt) \"\\u001b\$mapped\" else mapped.toString())"))
        assertTrue("修饰键只作用一次", block.contains("setModifiers(false, false)"))
        assertTrue("未映射的 Ctrl 组合走 typeText", block.contains("typeText(body)"))
    }

    @Test
    fun imeBackspaceConsumesModifiers() {
        val code = require("app/src/main/java/com/coda/mobileui/workspace/TerminalPage.kt")
        val start = code.indexOf("val text = next.text")
        assertTrue(start >= 0)
        val block = code.substring(start, minOf(code.length, start + 1800))
        val count = Regex("typeText\\(BACKSPACE\\)\\s*\\n\\s*consumeModifiers\\(\\)").findAll(block).count()
        assertTrue("两条退格分支都要消费修饰键：$count", count >= 2)
    }

    @Test
    fun markdownExternalSyncDropsStaleComposition() {
        val code = require("app/src/main/java/com/coda/mobileui/ui/CodaMarkdownEditor.kt")
        assertTrue(code.contains("fieldValue.copy(text = value, selection = TextRange(start, end), composition = null)"))
    }

    @Test
    fun documentPickerOnlySwallowsMissingActivity() {
        val code = require("app/src/main/java/com/coda/mobileui/ui/ComposePages.kt")
        assertFalse(code.contains("runCatching { documentLauncher.launch"))
        val catches = Regex(Regex.escape("catch (_: ActivityNotFoundException)")).findAll(code).count()
        assertTrue("语音与文档选择器都只捕 ActivityNotFoundException：$catches", catches >= 2)
    }

    @Test
    fun longPressOnlyRowDoesNotExposeClickSemantics() {
        val code = require("app/src/main/java/com/coda/mobileui/workspace/WorkspaceUi.kt")
        assertTrue(code.contains("row.longClick != null && row.click != null"))
        assertTrue(code.contains("detectTapGestures(onLongPress = { onLong.invoke() })"))
    }
}
