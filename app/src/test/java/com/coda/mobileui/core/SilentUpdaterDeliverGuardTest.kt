package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 静默更新交付回调的守卫（#926）。
 *
 * `SilentUpdater.deliver()` 负责把「已就绪」的结果切到主线程交给调用方的 `onReady`。
 * 两个调用点——主线程同步分支与后台线程 `Handler.post` 分支——都必须各自用 try/catch
 * 包住回调：静默路径的契约是「失败不提示、不崩溃」，而回调（例如去摸一个已销毁的 View）
 * 抛出的异常若逃逸，同步分支会崩掉调用方，post 分支会把异常抛给主 Looper 直接崩应用。
 *
 * 这里直接读源码锁住这两个调用点都被 try/catch 包住：任何把回调放回裸调用的回退，
 * 现有 `SilentUpdaterReadyTest` 仍然全绿（它只测 `Ready.usable()`），只有本守卫能拦住。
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

    /** 取出 `fun deliver(` 的整个函数体（按花括号配平，字符串与注释已在 [code] 里去掉）。 */
    private fun deliverBody(source: String): String {
        val start = source.indexOf("fun deliver(")
        require(start >= 0) { "SilentUpdater 里找不到 deliver()" }
        val open = source.indexOf('{', start)
        require(open > start) { "deliver() 没有函数体" }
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
        error("deliver() 的花括号不配平")
    }

    private fun deliverCode(): String? {
        val text = source("app/src/main/java/com/coda/mobileui/core/SilentUpdater.kt") ?: return null
        return deliverBody(code(text))
    }

    /**
     * 反射调用私有的 `deliver()`。
     *
     * JVM 单测里 android.jar 是桩（`isReturnDefaultValues = true`），
     * `Looper.getMainLooper()` 与 `Looper.myLooper()` 都返回 null，两者相等，
     * 因此这里走的是「同步分支」——正好是回调异常会直接崩掉调用方的那条路。
     */
    private fun deliver(
        onReady: ((UpdateChecker.Result, File) -> Unit)?,
        result: UpdateChecker.Result,
        file: File,
    ) {
        val method =
            SilentUpdater::class.java.getDeclaredMethod(
                "deliver",
                Function2::class.java,
                UpdateChecker.Result::class.java,
                File::class.java,
            )
        method.isAccessible = true
        method.invoke(SilentUpdater, onReady, result, file)
    }

    private fun result(): UpdateChecker.Result = UpdateChecker.Result(ok = true, hasUpdate = true, versionCode = 2, versionName = "0.0.2")

    @Test
    fun `同步分支里回调抛异常不会逃逸`() {
        // 只在「同步分支」成立的环境下断言，否则本用例对 post 分支是空测。
        assumeTrue(
            "当前环境不满足同步分支前提（myLooper != mainLooper），跳过行为断言",
            android.os.Looper.myLooper() == android.os.Looper.getMainLooper(),
        )
        val file = File("coda-2.apk")
        var invoked = false
        // 不期望抛出：deliver() 的契约是失败不提示、不崩溃（#926）。
        deliver(
            { _, _ ->
                invoked = true
                throw IllegalStateException("回调里摸了已销毁的 View")
            },
            result(),
            file,
        )
        assertTrue("同步分支没有调用回调，用例前提不成立", invoked)
    }

    @Test
    fun `回调拿到的结果与文件原样透传`() {
        assumeTrue(
            "当前环境不满足同步分支前提（myLooper != mainLooper），跳过行为断言",
            android.os.Looper.myLooper() == android.os.Looper.getMainLooper(),
        )
        val expected = result()
        val file = File("coda-2.apk")
        var got: Pair<UpdateChecker.Result, File>? = null
        deliver(
            { r, f -> got = r to f },
            expected,
            file,
        )
        assertEquals("回调应收到同一个结果与文件", expected to file, got)
    }

    @Test
    fun `两个回调调用点都被 try 包住`() {
        val body = deliverCode()
        assumeTrue("找不到 SilentUpdater.kt，跳过源码守卫", body != null)
        requireNotNull(body)
        val norm = body.replace(Regex("\\s+"), " ")
        // 恰好两处调用：主线程同步分支一处、Handler.post 分支一处。
        val calls = Regex("callback\\(result, file\\)").findAll(norm).count()
        assertEquals("deliver() 里应有两处 callback(result, file) 调用（同步分支 + post 分支）", 2, calls)
        // 两处调用都必须落在 try 块里：回退成裸调用时 try 数会少于调用数。
        val guarded =
            Regex("try \\{ callback\\(result, file\\) \\}")
                .findAll(norm)
                .count()
        assertEquals("deliver() 的两个回调调用点必须各自被 try 包住（#926）", 2, guarded)
        // 两处都必须 catch 并落日志，而不是把异常吞成空 catch 或继续外抛。
        val catches = Regex("catch \\(t: Exception\\) \\{ AppLog\\.e\\(").findAll(norm).count()
        assertEquals("deliver() 的每个 try 都要 catch 并 AppLog.e 记录（#926）", 2, catches)
    }
}
