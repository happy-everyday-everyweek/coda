package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 静默更新交付回调的守卫（#926）。
 *
 * `SilentUpdater.deliver()` 把「已就绪」的结果切到主线程，最终经由 [SilentUpdater.deliverNow]
 * 调用调用方的 `onReady` 回调。回调（例如去摸一个已销毁的 View）抛出的异常若逃逸：
 * 同步路径会崩掉调用方，post 路径会把异常抛给主 Looper 直接崩应用。
 *
 * #1028 重构后，回调的唯一执行点是 `deliverNow()`（`deliver()` 只负责 post 切线程）。
 * 这里直接读源码锁住该调用点被 try/catch 包住，并直接调用 `deliverNow()` 做行为断言：
 * 任何把回调放回裸调用的回退，现有 `SilentUpdaterReadyTest` 仍然全绿（它只测
 * `Ready.usable()`），只有本守卫能拦住。
 */
class SilentUpdaterDeliverGuardTest {
    private fun source(relative: String): String? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, relative)
            if (candidate.isFile) return candidate.readText()
            dir = dir.parentFile
        }
        return null
    }

    /**
     * 去掉注释，避免文档性的说明文字参与匹配。
     *
     * 按字符扫描而不是正则：源码里有 `"https://…"` 这类字符串字面量，一律按 `//`
     * 截断会把它们截成半个字符串，连花括号配平都会算错。
     */
    private fun code(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        var inString = false
        while (i < text.length) {
            val c = text[i]
            val next = text.getOrNull(i + 1)
            val escaped = inString && c == '\\'
            val quote = c == '"'
            val lineComment = !inString && c == '/' && next == '/'
            val blockComment = !inString && c == '/' && next == '*'
            when {
                escaped -> {
                    out.append(c)
                    if (i + 1 < text.length) out.append(text[i + 1])
                    i += 2
                    continue
                }

                quote -> {
                    inString = !inString
                    out.append(c)
                }

                lineComment -> {
                    while (i < text.length && text[i] != '\n') i++
                    continue
                }

                blockComment -> {
                    val end = text.indexOf("*/", i + 2)
                    i = if (end < 0) text.length else end + 2
                    continue
                }

                else -> {
                    out.append(c)
                }
            }
            i++
        }
        return out.toString()
    }

    /** 取出指定函数（如 `fun deliverNow(`）的整个函数体（按花括号配平，字符串与注释已在 [code] 里去掉）。 */
    private fun functionBody(
        source: String,
        signature: String,
    ): String {
        val start = source.indexOf(signature)
        require(start >= 0) { "SilentUpdater 里找不到 $signature" }
        val open = source.indexOf('{', start)
        require(open > start) { "$signature 没有函数体" }
        var depth = 0
        var i = open
        while (i < source.length) {
            when (source[i]) {
                '{' -> {
                    depth++
                }

                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open + 1, i)
                }
            }
            i++
        }
        error("$signature 的花括号不配平")
    }

    private fun deliverNowCode(): String? {
        val text = source("app/src/main/java/com/coda/mobileui/core/SilentUpdater.kt") ?: return null
        return functionBody(code(text), "fun deliverNow(")
    }

    private fun file(content: String): File {
        val dir = Files.createTempDirectory("silent-guard").toFile()
        dir.deleteOnExit()
        return File(dir, "coda-2.apk").apply {
            writeText(content)
            deleteOnExit()
        }
    }

    private fun result(): UpdateChecker.Result = UpdateChecker.Result(ok = true, hasUpdate = true, versionCode = 2, versionName = "0.0.2")

    @Test
    fun `回调抛异常不会逃逸且回调被执行`() {
        // JVM 单测里 android.jar 是桩，deliverNow 的主线程 check 通过；
        // 回调抛异常必须被 catch 包住、不向外逃逸，且回调确实被调用。
        val f = file("payload")
        var invoked = false
        SilentUpdater.deliverNow(
            callback = { _, _ ->
                invoked = true
                throw IllegalStateException("回调里摸了已销毁的 View")
            },
            result = result(),
            file = f,
        )
        assertTrue("deliverNow 没有调用回调，用例前提不成立", invoked)
    }

    @Test
    fun `回调拿到的结果与文件原样透传`() {
        val f = file("payload")
        val expected = result()
        var got: Pair<UpdateChecker.Result, File?>? = null
        SilentUpdater.deliverNow(
            callback = { r, file -> got = r to file },
            result = expected,
            file = f,
        )
        assertEquals("回调应收到同一个结果与文件", expected to f, got)
    }

    @Test
    fun `deliverNow 的回调调用点被 try 包住并落日志`() {
        val body = deliverNowCode()
        assumeTrue("找不到 SilentUpdater.kt，跳过源码守卫", body != null)
        requireNotNull(body)
        val norm = body.replace(Regex("\\s+"), " ")
        // 恰好一处回调调用，且落在 try 块里。
        val calls = Regex("callback\\(result, file\\)").findAll(norm).count()
        assertEquals("deliverNow() 应有一处 callback(result, file) 调用", 1, calls)
        val guarded =
            Regex("try \\{ callback\\(result, file\\) \\}").findAll(norm).count()
        assertEquals("deliverNow() 的回调调用必须被 try 包住（#926）", 1, guarded)
        // 必须 catch 并落日志，而不是把异常吞成空 catch 或继续外抛。
        val catches = Regex("catch \\(t: Exception\\) \\{ AppLog\\.e\\(").findAll(norm).count()
        assertEquals("deliverNow() 的 try 要 catch 并 AppLog.e 记录（#926）", 1, catches)
    }
}
