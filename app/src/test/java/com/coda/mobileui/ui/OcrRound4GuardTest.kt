package com.coda.mobileui.ui

import org.junit.Assert.assertEquals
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
        // 组词缩短不再是退格；唯一的退格路径仍必须消费 Ctrl/Alt。
        val backspace = Regex("""onBackspace = \{\s*typeText\(BACKSPACE\)\s*consumeModifiers\(\)\s*\}""")
        assertTrue("退格要消费修饰键", backspace.containsMatchIn(code))
    }

    @Test
    fun markdownExternalSyncDropsStaleComposition() {
        val code = require("app/src/main/java/com/coda/mobileui/ui/CodaMarkdownEditor.kt")
        assertTrue(code.contains("fieldValue.copy(text = value, selection = TextRange(start, end), composition = null)"))
    }

    @Test
    fun documentPickerOnlySwallowsMissingActivity() {
        val composeCode = require("app/src/main/java/com/coda/mobileui/ui/ComposePages.kt")
        val stateCode = require("app/src/main/java/com/coda/mobileui/ui/BotPageState.kt")
        val activityCatch = Regex("catch\\s*\\(\\s*_\\s*:\\s*ActivityNotFoundException\\s*\\)")
        val anyCatch = Regex("catch\\s*\\([^)]*\\)")

        val documentStart = composeCode.indexOf("LaunchedEffect(documentRequest)")
        val documentEnd = composeCode.indexOf("DisposableEffect(state)", documentStart)
        assertTrue("文档选择器请求守卫必须存在", documentStart >= 0 && documentEnd > documentStart)
        val documentBlock = composeCode.substring(documentStart, documentEnd)
        val documentLaunch = documentBlock.indexOf("documentLauncher.launch(arrayOf(\"*/*\"))")
        val documentCatch = documentBlock.indexOf("catch (_: ActivityNotFoundException)")
        assertTrue("文档选择器必须启动 OpenDocument", documentLaunch >= 0)
        assertTrue("文档选择器只在 launch 后捕获缺失 Activity", documentCatch > documentLaunch)
        assertEquals("ComposePages.kt 只能有一个 ActivityNotFoundException catch", 1, activityCatch.findAll(composeCode).count())
        assertEquals("文档启动块只能有一个、且必须是 ActivityNotFoundException catch", 1, anyCatch.findAll(documentBlock).count())
        assertTrue("文档启动块必须捕获 ActivityNotFoundException", activityCatch.findAll(documentBlock).count() == 1)
        assertFalse("文档启动不能用 runCatching 吞掉异常", documentBlock.contains("runCatching"))

        val voiceStart = stateCode.indexOf("fun launchPendingRecognizer")
        val voiceEnd = stateCode.indexOf("fun handleVoiceResult", voiceStart)
        assertTrue("语音识别启动守卫必须存在", voiceStart >= 0 && voiceEnd > voiceStart)
        val voiceBlock = stateCode.substring(voiceStart, voiceEnd)
        val voiceLaunch = voiceBlock.indexOf("launch()")
        val voiceCatch = voiceBlock.indexOf("catch (_: ActivityNotFoundException)")
        assertTrue("语音识别器必须启动 launcher", voiceLaunch >= 0)
        assertTrue("语音识别器只在 launch 后捕获缺失 Activity", voiceCatch > voiceLaunch)
        assertEquals("BotPageState.kt 只能有一个 ActivityNotFoundException catch", 1, activityCatch.findAll(stateCode).count())
        assertEquals("语音启动块只能有一个、且必须是 ActivityNotFoundException catch", 1, anyCatch.findAll(voiceBlock).count())
        assertTrue("语音启动块必须捕获 ActivityNotFoundException", activityCatch.findAll(voiceBlock).count() == 1)
        assertTrue("语音启动失败必须清理 pending generation", voiceBlock.contains("fallbackAsrGeneration = null"))
        assertTrue("语音启动失败必须提示无可用识别服务", voiceBlock.contains("toast(\"当前设备没有可用的语音识别服务\")"))
    }

    @Test
    fun longPressOnlyRowDoesNotExposeClickSemantics() {
        val code = require("app/src/main/java/com/coda/mobileui/workspace/WorkspaceUi.kt")
        assertTrue(code.contains("row.longClick != null && row.click != null"))
        assertTrue(code.contains("detectTapGestures(onLongPress = { onLong.invoke() })"))
    }
}
