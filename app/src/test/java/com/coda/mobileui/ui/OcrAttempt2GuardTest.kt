package com.coda.mobileui.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * OCR 第 2 轮（attempt 2，partial 45/51）finding 的源码守卫（#1136）。
 *
 * 只读源码、不依赖 Android 运行时，防止后续改动把修掉的回归带回来：
 *  - OAuthSheet / OAuthAccountSheet / OAuthAccountsSheet 的迟到回调要按流程代际（flowGen）丢弃；
 *  - 宠物精灵缓存键不能只用 skin.id（占位皮肤与真实 Clawd 同 id）；
 *  - 终端 IME 不得用正则 replaceFirst；
 *  - 思考完成时间只在流式结束（!streaming）后记录；
 *  - 发送手势要区分 Cancel；
 *  - 推理增量只在第一笔时 bump revision；
 *  - 文件页高亮有 120ms 去抖、压缩包错误路径也校验 archivePath；
 *  - 搜索页 open() 清理旧结果，结果列表用 LazyColumn；
 *  - gradle.properties 的 kotlin daemon 带堆上限。
 */
class OcrAttempt2GuardTest {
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
    fun oauthSheetLateCallbacksGuardedByFlowGeneration() {
        val code = require("app/src/main/java/com/coda/mobileui/OAuthSheet.kt")
        assertTrue("startConfirm 要按代际丢弃迟到结果", code.contains("if (closed || gen != flowGen) return@post"))
        assertTrue("commit 补取模型要按代际丢弃", code.contains("if (closed || gen != flowGen)"))
        assertTrue("poll 要按代际丢弃", code.contains("if (closed || !polling || gen != flowGen) return@post"))
        assertTrue("tick 要按代际丢弃", code.contains("if (closed || !polling || gen != flowGen) return"))
    }

    @Test
    fun oauthAccountSheetRunActionLateCallbackGuarded() {
        val code = require("app/src/main/java/com/coda/mobileui/OAuthAccountSheet.kt")
        assertTrue(code.contains("if (gen != flowGen) return@post"))
    }

    @Test
    fun oauthAccountsSheetLoadListAndCheckinAllGuarded() {
        val code = require("app/src/main/java/com/coda/mobileui/OAuthAccountsSheet.kt")
        assertTrue(code.contains("if (closed || takenOver || gen != flowGen) return@post"))
        assertTrue(code.contains("if (closed || gen != flowGen) return@post"))
        assertTrue(code.contains("if (gen == flowGen) busy = false"))
    }

    @Test
    fun petDrawCacheKeyedBySkinInstanceNotJustId() {
        val code = require("app/src/main/java/com/coda/mobileui/ui/CodaPetWidgets.kt")
        assertTrue("缓存键要带实例身份", code.contains("val cacheKey = System.identityHashCode(skin)"))
        assertTrue(code.contains("remember(cacheKey) { PetDrawCache(skin) }"))
        assertFalse("不能再只按 id 记缓存", code.contains("remember(skinKey) { PetDrawCache(skin) }"))
    }

    @Test
    fun petStageHasSingleTapHandler() {
        val code = require("app/src/main/java/com/coda/mobileui/ui/CodaPetWidgets.kt")
        val stageStart = code.indexOf("fun PetStage(")
        assertTrue(stageStart >= 0)
        val stageEnd = code.indexOf("fun ", stageStart + 10).let { if (it < 0) code.length else it }
        val stage = code.substring(stageStart, stageEnd)
        assertFalse("PetStage 不能再叠加一层 detectTapGestures", stage.contains("detectTapGestures"))
    }

    @Test
    fun terminalImeDoesNotUseRegexReplaceFirst() {
        val code = require("app/src/main/java/com/coda/mobileui/workspace/TerminalPage.kt")
        assertFalse(code.contains("replaceFirst("))
        assertTrue(code.contains("internal fun imeInserted("))
    }

    @Test
    fun reasoningDoneOnlyRecordedAfterStreamingEnds() {
        val chat = require("app/src/main/java/com/coda/mobileui/ui/MainChatPage.kt")
        val start = chat.indexOf("private fun MainReasoningBlock(")
        assertTrue(start >= 0)
        val block = chat.substring(start, start + 2500)
        assertTrue("doneAt 只在非流式分支取值", block.contains("if (streaming) {\n            null"))
        assertTrue(block.contains("remember(messageId) { host.reasoningDone.getOrPut(messageId)"))
    }

    @Test
    fun sendGestureRoutesCancelToOnCancelNotOnUp() {
        val chat = require("app/src/main/java/com/coda/mobileui/ui/MainChatPage.kt")
        val start = chat.indexOf("private fun Modifier.pointerInputSend(")
        assertTrue(start >= 0)
        val block = chat.substring(start, start + 1800)
        assertTrue("指针消失/被消费要按取消收尾", block.contains("change == null || change.isConsumed"))
        assertTrue(block.contains("cancelled = true"))
        assertTrue(block.contains("if (completed && !cancelled) onUp() else onCancel()"))
    }

    @Test
    fun reasoningDeltaOnlyBumpsFullRevisionOnce() {
        val code = require("app/src/main/java/com/coda/mobileui/MainActivity.kt")
        val start = code.indexOf("override fun onReasoningDelta(")
        assertTrue(start >= 0)
        val block = code.substring(start, start + 1200)
        assertTrue(block.contains("val firstDelta = existing == null"))
        assertTrue(block.contains("if (firstDelta) ui.revision++"))
    }

    @Test
    fun filesEditorHighlightsDebouncedAndArchiveErrorGuarded() {
        val code = require("app/src/main/java/com/coda/mobileui/workspace/FilesPage.kt")
        assertTrue(code.contains("const val HIGHLIGHT_DEBOUNCE_MS = 120L"))
        assertTrue(code.contains("delay(HIGHLIGHT_DEBOUNCE_MS)"))
        val guardCount =
            Regex(Regex.escape("if (token != archiveGeneration || archivePath != pathSnapshot) return@onError"))
                .findAll(code)
                .count()
        assertTrue("archive onError 也要校验 pathSnapshot", guardCount >= 1)
    }

    @Test
    fun searchPageResetsStaleRowsAndUsesLazyColumn() {
        val code = require("app/src/main/java/com/coda/mobileui/SessionSearchPage.kt")
        val openStart = code.indexOf("fun open()")
        val openEnd = code.indexOf("fun onQueryChanged(", openStart)
        val open = code.substring(openStart, openEnd)
        assertTrue(open.contains("rows = emptyList()"))
        assertTrue(open.contains("hintVisible = false"))
        assertTrue(open.contains("paintedQuery = \"\""))
        assertTrue(code.contains("LazyColumn("))
    }

    @Test
    fun searchPlaceholderMatchesSendPredicate() {
        val code = require("app/src/main/java/com/coda/mobileui/ui/ComposePages.kt")
        assertTrue(code.contains("if (state.input.isBlank()) {\n                        Text("))
    }

    @Test
    fun terminalKeyboardShownAfterFocusLands() {
        val code = require("app/src/main/java/com/coda/mobileui/workspace/TerminalPage.kt")
        assertTrue(code.contains("snapshotFlow { inputFocused }.first { it }"))
        assertTrue(code.contains(".onFocusChanged { inputFocused = it.isFocused }"))
    }

    @Test
    fun kotlinDaemonKeepsHeapLimit() {
        val src = source("gradle.properties")
        assumeTrue(src != null)
        assertTrue(src!!.contains("kotlin.daemon.jvmargs=-Xmx4096m -Dfile.encoding=UTF-8"))
    }
}
