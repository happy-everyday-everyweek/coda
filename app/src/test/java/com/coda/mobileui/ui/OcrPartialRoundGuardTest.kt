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
    fun strengthSliderIgnoresScrollGesturesOnRelease() {
        val code = require("app/src/main/java/com/coda/mobileui/ui/CodaWidgets.kt")
        assertTrue(code.contains("var moved = false"))
        assertTrue(code.contains("if (dx > slop || dy > slop) moved = true"))
        assertTrue(code.contains("if (!locked && !moved) {"))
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

    @Test
    fun chatImageDecodeOffMainThread() {
        val code = require("app/src/main/java/com/coda/mobileui/ui/MainChatPage.kt")
        assertTrue(
            "附件缩略图解码要在 IO 线程",
            code.contains("withContext(Dispatchers.IO) { host.decodeSampledBytes(bytes, 128) }"),
        )
        assertTrue(
            "全屏预览解码要在 IO 线程",
            code.contains("withContext(Dispatchers.IO) { runCatching { host.decodeSampledBytes(bytes, target) }"),
        )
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
