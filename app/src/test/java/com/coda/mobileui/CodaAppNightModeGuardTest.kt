package com.coda.mobileui

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 启动时应用夜间模式的两道防线（#884）。
 *
 * [CodaApp.readNightMode] 只保证「设置读得出来」；真正把取值交给
 * `AppCompatDelegate.setDefaultNightMode()` 的是 onCreate。若这条调用裸奔，
 * 取值非法时它自己抛出的 `IllegalArgumentException` 会直接让应用起不来，
 * 读设置时的回退就白写了。
 *
 * 这里按源码锁住两点：调用必须包在 try/catch 内、catch 回退「跟随系统」；
 * 读设置失败时仍返回「跟随系统」。两道防线任意一道被拆掉，用例立刻失败——
 * 这类启动期崩溃很难在设备上复现，只能靠守卫提前拦住。
 */
class CodaAppNightModeGuardTest {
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
     * 去掉注释，避免说明文字里的示例代码参与匹配。
     *
     * 与 `CoreRuntimeLibraryPathOrderTest` 同样按字符扫描：源码里的字符串字面量
     * （`"/proc/self/cmdline"`、`"\u0000"` 等）不能被 `//` 规则截断，
     * 否则花括号配平会算错。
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

    /** 取 `fun <name>(` 之后的函数体：按花括号配平，返回函数体绝对下标范围。 */
    private fun functionBody(
        code: String,
        signature: String,
    ): IntRange? {
        val start = code.indexOf(signature)
        if (start < 0) return null
        val open = code.indexOf('{', start)
        if (open < 0) return null
        val close = matchingBrace(code, open)
        if (close < 0) return null
        return open..close
    }

    /** 从 `open` 处的 `{` 起按花括号配平，返回与之配对的 `}` 下标；找不到返回 -1。 */
    private fun matchingBrace(
        code: String,
        open: Int,
    ): Int {
        if (open !in code.indices || code[open] != '{') return -1
        var depth = 0
        for (i in open until code.length) {
            when (code[i]) {
                '{' -> {
                    depth++
                }

                '}' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return -1
    }

    @Test
    fun `应用夜间模式包在 try-catch 内并回退跟随系统`() {
        val text = source("app/src/main/java/com/coda/mobileui/CodaApp.kt")
        assumeTrue("找不到 CodaApp.kt 源码，跳过源码级守卫", text != null)
        val code = code(text!!)
        val onCreate = functionBody(code, "fun onCreate(")
        assertTrue("CodaApp.kt 里找不到 onCreate()", onCreate != null)

        val call = "AppCompatDelegate.setDefaultNightMode(readNightMode())"
        val callAt = code.indexOf(call, onCreate!!.first)
        assertTrue("#884：onCreate 里不再应用夜间模式（readNightMode() 的调用点丢了）", callAt in onCreate)
        assertTrue(
            "#884：readNightMode() 的取值应只有一个应用点，多出来的调用要一并纳入防线",
            code.indexOf(call, callAt + 1) !in onCreate,
        )

        var guarded = false
        var tryAt = code.indexOf("try {", onCreate.first)
        while (tryAt in onCreate) {
            val tryOpen = code.indexOf('{', tryAt)
            val tryClose = matchingBrace(code, tryOpen)
            if (tryClose < 0 || tryClose > onCreate.last) break

            var p = tryClose + 1
            while (p < code.length && code[p].isWhitespace()) p++
            if (!code.startsWith("catch", p)) {
                tryAt = code.indexOf("try {", tryClose + 1)
                continue
            }
            val catchOpen = code.indexOf('{', p)
            val catchClose = matchingBrace(code, catchOpen)
            if (catchClose < 0) break
            val fallback = "AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)"
            if (callAt in (tryOpen + 1)..<tryClose && code.substring(catchOpen + 1, catchClose).contains(fallback)) {
                guarded = true
                break
            }
            tryAt = code.indexOf("try {", tryClose + 1)
        }
        assertTrue(
            "#884：setDefaultNightMode(readNightMode()) 必须包在 try/catch 内，" +
                "catch 回退 MODE_NIGHT_FOLLOW_SYSTEM——否则取值非法时启动仍会崩",
            guarded,
        )
    }

    @Test
    fun `读设置失败时回退跟随系统`() {
        val text = source("app/src/main/java/com/coda/mobileui/CodaApp.kt")
        assumeTrue("找不到 CodaApp.kt 源码，跳过源码级守卫", text != null)
        val code = code(text!!)
        // readNightMode 是表达式函数体（`= try { … }`），没有函数体花括号，
        // 只能按「签名到下一个声明」截取，不能复用 functionBody()。
        val readAt = code.indexOf("fun readNightMode(")
        val nextAt = code.indexOf("private companion object", readAt)
        assertTrue("CodaApp.kt 里找不到 readNightMode()", readAt >= 0 && nextAt > readAt)
        val body = code.substring(readAt, nextAt)
        assertTrue(
            "#884：readNightMode() 仍要先读设置里的主题模式",
            body.contains("SettingsStore.get(this).nightMode"),
        )
        assertTrue(
            "#884：读设置抛异常时必须回退 MODE_NIGHT_FOLLOW_SYSTEM，不能让应用起不来",
            body.contains("AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM"),
        )
    }
}
