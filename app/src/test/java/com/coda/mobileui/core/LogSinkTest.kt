package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch

/**
 * 日志落盘。
 *
 * 关键是「调用方不阻塞」：内核日志既来自高频 stderr 线程也来自主线程，
 * 同步写盘会把 IO 与锁等待压到主线程上。
 */
class LogSinkTest {
    private fun target(): File {
        val dir = Files.createTempDirectory("logsink").toFile()
        dir.deleteOnExit()
        return File(dir, "core.log").apply { deleteOnExit() }
    }

    private fun awaitContent(
        file: File,
        expected: Int,
    ): List<String> {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (file.isFile && file.readLines().size >= expected) break
            Thread.sleep(20)
        }
        return if (file.isFile) file.readLines() else emptyList()
    }

    @Test
    fun `lines are written in order`() {
        val file = target()
        // OCR #819：构造期不再发布 this，写线程由调用方显式 start。
        val sink = LogSink(file).also { it.start() }
        for (i in 1..50) sink.offer("line$i")
        val lines = awaitContent(file, 50)
        sink.close()
        assertEquals(50, lines.size)
        assertEquals("line1", lines.first())
        assertEquals("line50", lines.last())
    }

    @Test
    fun `offering never blocks the caller`() {
        val file = target()
        val sink = LogSink(file).also { it.start() }
        val started = System.currentTimeMillis()
        // 远超队列容量：满了要丢最旧的，而不是把调用线程挂住。
        for (i in 1..20_000) sink.offer("burst$i")
        val elapsed = System.currentTimeMillis() - started
        sink.close()
        assertTrue("入队耗时过长：${elapsed}ms", elapsed < 3_000)
    }

    @Test
    fun `close flushes what is still queued`() {
        val file = target()
        val sink = LogSink(file).also { it.start() }
        sink.offer("tail-a")
        sink.offer("tail-b")
        sink.close()
        // close 之后写线程仍会把队列排空。
        val lines = awaitContent(file, 2)
        assertTrue(lines.contains("tail-b"))
    }

    @Test
    fun `offers after close are counted as dropped and never written`() {
        val file = target()
        // 不 start：close() 走 drainSync() 同步排空，正对 #917 的现场
        // ——drainSync 返回后已经没有消费者，此后 offer() 的行只能计入 dropped。
        val sink = LogSink(file)
        sink.offer("kept")
        sink.close()

        sink.offer("late-a")
        sink.offer("late-b")

        // 修复前这里只查 running 就直接 return：行无声消失，dropped 仍是 0。
        assertEquals(2L, sink.dropped)
        val lines = if (file.isFile) file.readLines() else emptyList()
        assertEquals(listOf("kept"), lines)
    }

    @Test
    fun `lines racing with close are either written or counted as dropped`() {
        // close() 与 offer() 并发时，每个 offer 的行都必须有归宿：
        // 要么落盘，要么计入 dropped；不许出现「没写也没计数」的第三种结局。
        repeat(20) {
            val file = target()
            val sink = LogSink(file) // 不 start：close() 的同步排空与 offer() 直接抢队列
            val total = 500
            val gate = CountDownLatch(1)
            val writer =
                Thread {
                    gate.await()
                    repeat(total) { i -> sink.offer("race$i") }
                }
            writer.start()
            gate.countDown()
            sink.close()
            writer.join()

            val written = if (file.isFile) file.readLines().size else 0
            assertEquals(total.toLong(), written.toLong() + sink.dropped)
        }
    }
}
