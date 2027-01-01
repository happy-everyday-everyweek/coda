package com.coda.mobileui.core

import com.coda.mobileui.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 内核启动环境的装配顺序（#880）。
 *
 * `zcode` 的 `DT_RUNPATH` 是构建机上的 Termux 路径 `/data/data/com.termux/files/usr/lib`，
 * 设备上不存在，随包共享库（`libz.so.1` 等）只能靠 `LD_LIBRARY_PATH=files/core/lib` 解析。
 * 而 [LinuxEnv.env] 为了不让 proot/终端继承内核库目录，会显式返回
 * `"LD_LIBRARY_PATH" to ""`；`CoreRuntime.start()` 若在合并这份补丁之前设置
 * `LD_LIBRARY_PATH`，就会被空值覆盖，内核启动即
 * `CANNOT LINK EXECUTABLE ... library "libz.so.1" not found`（退出码 1）。
 *
 * 这条守卫直接读源码，锁住「合并终端环境之后才设置 LD_LIBRARY_PATH」的顺序：
 * 顺序一旦改回去，用例立刻失败，而其它用例全绿也掩盖不了。
 */
class CoreRuntimeLibraryPathOrderTest {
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
     * 按字符扫描而不是正则：源码里有大量 `"https://…"` 这样的字符串字面量，
     * 一律按 `//` 截断会把它们截成半个字符串，连花括号配平都会算错。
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

    /** 取 `fun <name>(` 之后的函数体：按花括号配平，返回函数体的起止下标。 */
    private fun functionBody(
        code: String,
        signature: String,
    ): IntRange? {
        val start = code.indexOf(signature)
        if (start < 0) return null
        val open = code.indexOf('{', start)
        if (open < 0) return null
        var depth = 0
        for (i in open until code.length) {
            when (code[i]) {
                '{' -> {
                    depth++
                }

                '}' -> {
                    depth--
                    if (depth == 0) return open..i
                }
            }
        }
        return null
    }

    @Test
    fun `only the real app server starts SEA and it uses the app storage and data roots`() {
        val code = code(requireNotNull(source("app/src/main/java/com/coda/mobileui/core/CoreRuntime.kt")))
        assertTrue("--version also unpacks the SEA tools", !code.contains("\"--version\""))
        val body = code.substring(requireNotNull(functionBody(code, "fun start(")))
        assertTrue(body.contains("\"app-server\", \"--stdio\""))
        for ((name, path) in mapOf(
            "ZCODE_STORAGE_DIR" to "storageDir",
            "ZCODE_DATA_BASE_DIR" to "dataDir",
            "HOME" to "homeDir",
            "TMPDIR" to "tmpDir",
        )) {
            val assignment = body.indexOf("env[\"$name\"] = $path.absolutePath")
            assertTrue(name, assignment in 0 until body.indexOf("pb.start()"))
        }
    }

    @Test
    fun `LD_LIBRARY_PATH 在合并终端环境之后设置`() {
        val text = source("app/src/main/java/com/coda/mobileui/core/CoreRuntime.kt")
        assumeTrue("找不到 CoreRuntime.kt 源码，跳过源码级守卫", text != null)
        val code = code(text!!)
        val body = functionBody(code, "fun start(")
        assertTrue("CoreRuntime.kt 里找不到 start()", body != null)

        val scope = code.substring(body!!)
        val setLibraryPath = scope.indexOf("env[\"LD_LIBRARY_PATH\"] =")
        assertTrue("#880：start() 不再给内核设置 LD_LIBRARY_PATH", setLibraryPath >= 0)

        // 两处合并点：内置 Linux 环境的补丁，以及退回拓展终端时的补丁。
        val mergeLinux = scope.indexOf("for ((key, value) in linux.env())")
        val mergeTerminal = scope.indexOf("for ((key, value) in terminal.env())")
        assertTrue("start() 里找不到 LinuxEnv.env() 的合并点", mergeLinux >= 0)
        assertTrue("start() 里找不到拓展终端 env() 的合并点", mergeTerminal >= 0)
        assertTrue(
            "#880：LD_LIBRARY_PATH 必须在 LinuxEnv.env() 合并之后设置，否则被其中的空值覆盖",
            setLibraryPath > mergeLinux,
        )
        assertTrue(
            "#880：LD_LIBRARY_PATH 必须在拓展终端 env() 合并之后设置，否则被其中的空值覆盖",
            setLibraryPath > mergeTerminal,
        )
        val start = scope.indexOf("pb.start()")
        assertTrue("LD_LIBRARY_PATH 要在拉起进程之前设置", start > setLibraryPath)
    }

    @Test
    fun `LinuxEnv 仍然把继承的 LD_LIBRARY_PATH 置空`() {
        // 这条是上面顺序守卫的前提：若 LinuxEnv 不再置空，顺序就无关紧要了，
        // 届时应该连同守卫一起重新评估，而不是让它默默失效。
        val text = source("app/src/main/java/com/coda/mobileui/core/LinuxEnv.kt")
        assumeTrue("找不到 LinuxEnv.kt 源码，跳过源码级守卫", text != null)
        val code = code(text!!)
        val body = functionBody(code, "fun env(): Map<String, String>")
        assertTrue("LinuxEnv.kt 里找不到 env()", body != null)
        assertTrue(
            "LinuxEnv.env() 必须继续显式置空 LD_LIBRARY_PATH（proot/终端不能继承内核库目录）",
            code.substring(body!!).contains("\"LD_LIBRARY_PATH\" to \"\""),
        )
    }

    @Test
    fun `合并会覆盖先设置的值，所以顺序就是修复本身`() {
        // 用 Map 语义重放两种顺序，说明「先设置、后合并」为什么必然丢掉 core/lib：
        // LinuxEnv.env() 里的空字符串会盖掉先前写入的路径。
        val coreLib = "/data/user/0/${BuildConfig.APPLICATION_ID}/files/core/lib"
        val terminalPatch = mapOf("LD_LIBRARY_PATH" to "")

        val preFix = LinkedHashMap<String, String>()
        preFix["LD_LIBRARY_PATH"] = coreLib
        terminalPatch.forEach { (key, value) -> preFix[key] = value }
        assertEquals("修复前的顺序会让内核失去自己的库搜索路径", "", preFix["LD_LIBRARY_PATH"])

        val fixed = LinkedHashMap<String, String>()
        terminalPatch.forEach { (key, value) -> fixed[key] = value }
        fixed["LD_LIBRARY_PATH"] = coreLib
        assertEquals("修复后的顺序保证内核能用 core/lib 解析 libz.so.1", coreLib, fixed["LD_LIBRARY_PATH"])
    }
}
