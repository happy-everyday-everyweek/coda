package com.coda.mobileui

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 进程名读不出时的回退要留日志（#885）。
 *
 * [CodaApp.isMainProcess] 在 API 28+ 用 `Application.getProcessName()`，低版本读
 * `/proc/self/cmdline`；两者都可能返回 `null`（cmdline 不可读、进程名拿不到）。
 * 回退策略是「按主进程处理」——宁可多初始化，不能让主进程漏掉 MCP / 扩展；
 * 但这个回退一旦无声，子进程（`:crash` 等）也走到同一条回退时，就会撞上 #818
 * 式的端口冲突 / 并发写运行目录，现场没有任何日志线索可以定位。
 *
 * 修复（PR #881）把回退改成 `AppLog.w` 打一条告警再返回 `true`。这里按源码锁住
 * 三点：回退分支存在、回退分支里有告警日志、回退分支返回 `true`。删掉日志或
 * 回退，用例立刻失败。
 */
class CodaAppProcessNameGuardTest {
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
     * 与 `CodaAppNightModeGuardTest` 同样按字符扫描：源码里的字符串字面量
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
    fun `进程名读不出时回退主进程并留下告警日志`() {
        val text = source("app/src/main/java/com/coda/mobileui/CodaApp.kt")
        assumeTrue("找不到 CodaApp.kt 源码，跳过源码级守卫", text != null)
        val code = code(text!!)
        val isMain = functionBody(code, "fun isMainProcess(")
        assertTrue("CodaApp.kt 里找不到 isMainProcess()", isMain != null)
        val body = code.substring(isMain!!.first, isMain.last)

        // 回退分支必须存在，且用 `name == null` 判定。
        val nullAt = body.indexOf("name == null")
        assertTrue("#885：isMainProcess() 里找不到 `name == null` 的回退判定", nullAt >= 0)

        val ifOpen = body.indexOf('{', nullAt)
        assertTrue("#885：`name == null` 之后没有回退分支体", ifOpen > nullAt)
        val ifClose = matchingBrace(body, ifOpen)
        assertTrue("#885：`name == null` 的回退分支花括号配平失败", ifClose > ifOpen)
        val branch = body.substring(ifOpen + 1, ifClose)

        // 回退必须留日志线索，不能无声。
        assertTrue(
            "#885：进程名读不出时必须用 AppLog.w 留一条告警日志，" +
                "否则子进程也走回退时（#818 式冲突）现场无从诊断",
            branch.contains("AppLog.w(TAG, \"无法识别进程名，按主进程处理\")"),
        )

        // 回退策略仍是「按主进程处理」，即返回 true。
        assertTrue(
            "#885：进程名读不出时应按主进程处理（return true），不能让主进程漏掉 MCP/扩展",
            branch.contains("return true"),
        )

        // 非回退路径仍按进程名与包名是否相等判定。
        assertTrue(
            "#885：读得到进程名时仍应 `return name == packageName`",
            body.contains("return name == packageName"),
        )
    }
}
