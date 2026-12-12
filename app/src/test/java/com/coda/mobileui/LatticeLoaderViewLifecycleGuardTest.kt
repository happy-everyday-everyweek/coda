package com.coda.mobileui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * LatticeLoaderView 生命周期回调的自动续播守卫（#974）。
 *
 * 根因：`onVisibilityChanged` / `onWindowVisibilityChanged` 当初把续播条件写成
 * `!animating && isAttachedToWindow`。这个判断无法区分两种情况：
 *  - 生命周期自己暂停的动画（曾 `start()` 过，因 GONE / 窗口不可见被 `stop()`）；
 *  - 调用方显式 `stop()` 的动画、以及从未 `start()` 的视图。
 * 于是 activity 退后台（window GONE → stop，早已停时是无操作）再回来（VISIBLE）
 * 会把调用方刻意停掉的动画偷偷复活；从未启动过的视图也会被自动拉起。
 *
 * 修复：只有「生命周期自己暂停」时才置 `pausedByLifecycle`，续播严格以它为准，
 * 显式 `stop()` 与从未 `start()` 的状态保持静止。
 *
 * 这里既按源码锁住修复后的形状，也用状态机重放两种实现的差异，确保把条件改回
 * `!animating` 会立刻失败——仅靠其它用例全绿是发现不了这次回归的。
 */
class LatticeLoaderViewLifecycleGuardTest {
    // ------------------------------------------------------------ 源码级守卫

    private fun source(relative: String): String? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, relative)
            if (candidate.isFile) return candidate.readText()
            dir = dir.parentFile
        }
        return null
    }

    /** 去掉注释，避免文档性说明文字（本文件注释里就写着旧的 `!animating`）参与匹配。 */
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
    fun `生命周期回调按 pausedByLifecycle 而非 animating 续播`() {
        val text = source("app/src/main/java/com/coda/mobileui/LatticeLoaderView.kt")
        assumeTrue("找不到 LatticeLoaderView.kt 源码，跳过源码级守卫", text != null)
        val code = code(text!!)

        for (signature in listOf("fun onVisibilityChanged(", "fun onWindowVisibilityChanged(")) {
            val body = functionBody(code, signature)
            assertTrue("LatticeLoaderView.kt 里找不到 $signature", body != null)
            val scope = code.substring(body!!)

            // 旧实现的自检测：`!animating` 续播是这次 bug 的根。
            assertFalse(
                "#974：$signature 不能用 !animating 续播，显式 stop()/未启动的视图会被复活",
                scope.contains("!animating && isAttachedToWindow"),
            )

            // 暂停分支：进不可见时先记录「这次是生命周期自己停的」再 stop()。
            val markPaused = scope.indexOf("pausedByLifecycle = animating")
            val stopCall = scope.indexOf("stop()")
            assertTrue("#974：$signature 暂停分支要设置 pausedByLifecycle = animating", markPaused >= 0)
            assertTrue("#974：$signature 要先记录再 stop()", stopCall >= 0 && stopCall > markPaused)

            // 续播分支：以 pausedByLifecycle 为条件，并消费掉它。
            assertTrue(
                "#974：$signature 续播必须以 pausedByLifecycle 为条件",
                scope.contains("pausedByLifecycle && isAttachedToWindow"),
            )
            val clearPaused = scope.indexOf("pausedByLifecycle = false")
            val startCall = scope.indexOf("start(offsetMs)")
            assertTrue("#974：$signature 续播时应消费 pausedByLifecycle", clearPaused >= 0)
            assertTrue("#974：$signature 要先清标志再续播", startCall >= 0 && startCall > clearPaused)
        }
    }

    // ------------------------------------------------------------ 行为级重放

    /**
     * 用同一组「窗口可见性 / attach」事件重放两种实现，只看动画是否在跑。
     * [fixed] 为 true 时是修复后的语义，false 时还原成旧的 `!animating` 续播。
     */
    private class Model(
        val fixed: Boolean,
    ) {
        var animating = false
            private set
        var pausedByLifecycle = false
            private set

        fun start() {
            animating = true
        }

        fun stop() {
            animating = false
        }

        fun windowChanged(
            visible: Boolean,
            attached: Boolean,
        ) {
            if (!visible) {
                if (fixed) pausedByLifecycle = animating
                stop()
            } else if ((if (fixed) pausedByLifecycle else !animating) && attached) {
                if (fixed) pausedByLifecycle = false
                start()
            }
        }
    }

    @Test
    fun `显式 stop 后进退后台再回来不会被复活`() {
        // 调用方主动 stop()（例如本轮结束收起 loader），随后 activity 退后台再回前台。
        // 旧实现：退后台时 stop() 是无操作，回前台 !animating 成立 → 重新 start（bug）。
        // 修复后：生命周期没暂停过任何东西，回前台保持静止。
        val buggy = Model(fixed = false)
        buggy.start()
        buggy.stop() // 显式停止
        buggy.windowChanged(visible = false, attached = true) // 退后台
        buggy.windowChanged(visible = true, attached = true) // 回前台
        assertTrue("旧实现会把显式停止的动画复活（此断言本身用于说明根因）", buggy.animating)

        val fixed = Model(fixed = true)
        fixed.start()
        fixed.stop() // 显式停止
        fixed.windowChanged(visible = false, attached = true)
        fixed.windowChanged(visible = true, attached = true)
        assertFalse("#974：显式 stop() 的动画不得在回前台时被复活", fixed.animating)
    }

    @Test
    fun `从未启动的视图回前台不会被自动拉起`() {
        val buggy = Model(fixed = false)
        buggy.windowChanged(visible = false, attached = true)
        buggy.windowChanged(visible = true, attached = true)
        assertTrue("旧实现会把从未 start() 的视图自动拉起（此断言本身用于说明根因）", buggy.animating)

        val fixed = Model(fixed = true)
        fixed.windowChanged(visible = false, attached = true)
        fixed.windowChanged(visible = true, attached = true)
        assertFalse("#974：从未 start() 的视图回前台应保持静止", fixed.animating)
    }

    @Test
    fun `生命周期自己暂停的动画回前台会续播`() {
        // 正在运行时退到后台（窗口不可见）→ 被生命周期暂停 → 回前台应继续跑。
        val fixed = Model(fixed = true)
        fixed.start()
        fixed.windowChanged(visible = false, attached = true)
        assertFalse("退后台应暂停正在运行的动画", fixed.animating)
        fixed.windowChanged(visible = true, attached = true)
        assertTrue("#974：生命周期自己暂停的动画回前台应续播", fixed.animating)
        assertFalse("续播后 pausedByLifecycle 应被消费", fixed.pausedByLifecycle)
    }
}
