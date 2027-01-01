package com.coda.mobileui.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * OCR 第 3 轮（run 51484071829，head bf9617c2，partial 28/51、23 文件 provider 失败）
 * 真实 finding 的源码守卫（#1136）。只读源码，不依赖 Android 运行时。
 */
class OcrPartialRoundGuardTest {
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
    fun sheetPanelConsumesTapsSoScrimDoesNotDismiss() {
        val code = require("app/src/main/java/com/coda/mobileui/ui/ComposeCodaSheet.kt")
        val panelStart = code.indexOf("private fun SheetPanel(")
        assertTrue(panelStart >= 0)
        val panel = code.substring(panelStart, minOf(code.length, panelStart + 8000))
        assertTrue("面板空白处要吃掉点击", panel.contains(".pointerInput(Unit) { detectTapGestures { } }"))
    }

    @Test
    fun closeRequestDoesNotLeakAcrossSheetLifecycle() {
        val code = require("app/src/main/java/com/coda/mobileui/ui/ComposeCodaSheet.kt")
        val showStart = code.indexOf("fun show()")
        val show = code.substring(showStart, showStart + 1200)
        assertTrue("show() 要复位上一页的关闭拦截", show.contains("onCloseRequestBlock = null"))
        val dismissStart = code.indexOf("fun dismiss(force: Boolean = false)")
        val dismiss = code.substring(dismissStart, dismissStart + 1500)
        assertTrue("真正关闭后要清掉关闭拦截", dismiss.contains("onCloseRequestBlock = null"))
    }

    @Test
    fun petHoldingReleasedWhenPointerInputRestarts() {
        val code = require("app/src/main/java/com/coda/mobileui/ui/CodaPetWidgets.kt")
        assertTrue(code.contains("DisposableEffect(actor, skinKey)"))
        assertTrue(code.contains("if (state.holding) state.hold(false)"))
    }

    @Test
    fun botMarkdownBodyRemembered() {
        val code = require("app/src/main/java/com/coda/mobileui/ui/ComposePages.kt")
        assertTrue(code.contains("remember(message.text, textColor) {"))
    }

    @Test
    fun terminalBlinkDoesNotRebuildTranscriptBody() {
        val code = require("app/src/main/java/com/coda/mobileui/workspace/TerminalPage.kt")
        val blinkAt = code.indexOf("cursorOn = !cursorOn")
        assertTrue(blinkAt >= 0)
        val blink = code.substring(maxOf(0, blinkAt - 300), minOf(code.length, blinkAt + 300))
        assertFalse("闪烁循环不能再自增 transcriptVersion", blink.contains("transcriptVersion"))
        assertTrue(code.contains("remember(transcriptVersion) { bodyText() }"))
        assertTrue(code.contains("remember(transcriptVersion, cursorOn) { tailText() }"))
    }

    private fun String.blockFrom(marker: String): String {
        val start = indexOf(marker)
        assertTrue("找不到 $marker", start >= 0)
        var depth = 0
        for (i in start until length) {
            when (this[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return substring(start, i + 1)
            }
        }
        error("代码块未闭合：$marker")
    }

    @Test
    fun chatImageDecodeOffMainThread() {
        val ui = require("app/src/main/java/com/coda/mobileui/ui/MainChatPage.kt")
        for (entry in listOf("MainAttachmentRow", "MainImagePreview")) {
            val surface = ui.blockFrom("fun $entry(")
            assertTrue("$entry 默认要委托控制器加载", surface.contains("host.zc::loadImagePreview"))
            assertTrue("$entry 要使用共享预览逻辑", surface.contains("rememberImagePreview("))
        }
        val effect = ui.blockFrom("fun rememberImagePreview(").blockFrom("LaunchedEffect(")
        assertTrue("要直接从主线程的 LaunchedEffect 调用加载器", effect.contains("load(") && !effect.contains("withContext("))
        for (api in listOf("readAttachment", "readBytes(", "decodeSampled", "BitmapFactory", "ImageDecoder", "Base64.decode")) {
            assertFalse("聊天页不能绕过控制器自行读取或解码图片：$api", ui.contains(api))
        }

        // Compose 测试校验 load 在主线程调用；真正的解码必须全部留在控制器的 IO 块内。
        val controller = require("app/src/main/java/com/coda/mobileui/core/ZController.kt")
        val load = controller.blockFrom("suspend fun loadImagePreview(")
        val io = load.blockFrom("withContext(Dispatchers.IO)")
        for (decode in listOf("decodeImagePreview(", "decodeInlineImage(")) {
            assertTrue("$decode 要在 IO 线程执行", io.contains(decode))
            assertFalse("不能在 IO 块外调用 $decode", load.replace(io, "").contains(decode))
        }
    }

    @Test
    fun filesRightPaneSizesComputedInBackground() {
        val code = require("app/src/main/java/com/coda/mobileui/workspace/FilesPage.kt")
        assertTrue(code.contains("private var rightChildren by mutableStateOf<List<EntryInfo>?>(null)"))
        assertTrue(code.contains("private fun rightEntryRow(info: EntryInfo): WsRow"))
    }

    @Test
    fun oauthSheetResetInterruptsWorkers() {
        val code = require("app/src/main/java/com/coda/mobileui/OAuthSheet.kt")
        val start = code.indexOf("private fun resetFlow()")
        val block = code.substring(start, start + 1500)
        assertTrue(block.contains("for (thread in workers) thread.interrupt()"))
    }

    @Test
    fun checkinAllResetsBusyWhenSubmitFails() {
        val code = require("app/src/main/java/com/coda/mobileui/OAuthAccountsSheet.kt")
        assertTrue(code.contains("private fun submit(work: () -> Unit): Boolean"))
        assertTrue(code.contains("if (!submitted) busy = false"))
    }

    @Test
    fun darkConfigurationSingleSource() {
        val code = require("app/src/main/java/com/coda/mobileui/ui/Theme.kt")
        assertTrue(code.contains("internal fun isDarkConfiguration(context: Context): Boolean = PaletteColors.isDark(context)"))
    }
}
