package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 满队列入队路径的守卫（#916）。
 *
 * `LogSink.offer()` 在队列满时的重试循环原本是
 *
 * ```kotlin
 * while (!queue.offer(line)) {
 *     if (queue.poll() == null) continue
 *     droppedCount.incrementAndGet()
 * }
 * ```
 *
 * 两处问题：`poll()` 返回 null（另一个消费者刚取空、容量正在恢复）时直接 `continue`，
 * 等于在调用线程上空转烧 CPU——调用方可能是主线程，而本类的存在意义恰恰是不让日志
 * 拖住业务；另外 `close()` 之后 `offer()` 只查 `running` 就静默返回，这些行既没人写
 * 也不计入 `dropped`，日志里「缺了一段」却看不出来。
 *
 * 这里既做行为断言（丢弃计数），也直接读源码锁住「满队列重试要主动让出 CPU」这一点：
 * 只是把 `continue` 改成 `Thread.yield()` 的修复，任何行为用例都很难稳定区分，
 * 源码守卫才是能拦住回退的那一层。
 */
class LogSinkOfferGuardTest {
    /**
     * 入队行数，远大于 [LogSink] 的队列容量（4096）：用例不直接依赖那个常量，
     * 容量哪天调小也照样填满；万一调大到这里，`afterFill` 的断言会明确报错。
     */
    private val fill = 20_000

    private fun target(): File {
        val dir = Files.createTempDirectory("logsink-offer").toFile()
        dir.deleteOnExit()
        return File(dir, "core.log").apply { deleteOnExit() }
    }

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
     * 去掉注释，避免说明文字参与匹配。
     *
     * 按字符扫描而不是按 `//` 截断：源码里有 `"https://…"` 这类字符串字面量，
     * 一律截断会把它们截成半个字符串，后续的花括号配平就全错了。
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

    /** 取出 `fun offer(` 的整个函数体（按花括号配平，字符串与注释已在 [code] 里去掉）。 */
    private fun offerBody(source: String): String {
        val start = source.indexOf("fun offer(")
        require(start >= 0) { "LogSink 里找不到 offer()" }
        val open = source.indexOf('{', start)
        require(open > start) { "offer() 没有函数体" }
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
        error("offer() 的花括号不配平")
    }

    private fun offerCode(): String? {
        val text = source("app/src/main/java/com/coda/mobileui/core/LogSink.kt") ?: return null
        return offerBody(code(text))
    }

    @Test
    fun `满队列重试时主动让出 CPU，而不是空转`() {
        val body = offerCode()
        assumeTrue("找不到 LogSink.kt，跳过源码守卫", body != null)
        requireNotNull(body)
        // 修复前的形态：poll 为 null 就 continue，循环里没有任何让步。
        assertFalse(
            "满队列重试里出现 `if (queue.poll() == null) continue`：这正是 #916 报的 busy-spin",
            body.replace(Regex("\\s+"), " ").contains("if (queue.poll() == null) continue"),
        )
        assertTrue(
            "满队列重试没有 Thread.yield()：队列满且容量正在恢复时会在调用线程上空转（#916）",
            body.contains("Thread.yield()"),
        )
    }

    @Test
    fun `每一条丢弃都计入 dropped，包括 close 之后被拒的行`() {
        val body = offerCode()
        assumeTrue("找不到 LogSink.kt，跳过源码守卫", body != null)
        requireNotNull(body)
        // 三处：close 后拒收、挤掉最旧一行、入队后复检又被 close 摘走。
        val counted = Regex("droppedCount\\.incrementAndGet\\(\\)").findAll(body).count()
        assertTrue("offer() 里只找到 $counted 处丢弃计数，应为 3 处（#916）", counted >= 3)
        assertTrue(
            "close() 之后的拒收没有计入 dropped：这些行既没落盘也不会出现在 dropped 里",
            body.replace(Regex("\\s+"), " ").contains("if (closed.get() || !running) { droppedCount.incrementAndGet()"),
        )
    }

    @Test
    fun `队列满时挤掉最旧行并逐条计数`() {
        val file = target()
        // 不 start：没有消费者，队列稳定停在容量上限，溢出行为完全确定。
        val sink = LogSink(file)
        repeat(fill) { sink.offer("fill$it") }
        val afterFill = sink.dropped
        assertTrue("填了 $fill 行仍无丢弃，容量假设已失效，请更新本用例", afterFill > 0)
        repeat(50) { sink.offer("extra$it") }
        assertEquals("队列已满时每多入队一行应恰好丢弃一行", afterFill + 50, sink.dropped)
        sink.close()
    }

    @Test
    fun `close 之后的入队被拒收并计入 dropped`() {
        val file = target()
        val sink = LogSink(file).also { it.start() }
        sink.close()
        val before = sink.dropped
        repeat(3) { sink.offer("late$it") }
        assertEquals("close() 之后的行没人写，必须计入 dropped", before + 3, sink.dropped)
    }
}
