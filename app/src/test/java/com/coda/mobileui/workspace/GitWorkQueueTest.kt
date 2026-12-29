package com.coda.mobileui.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class GitWorkQueueTest {
    private val workers = ArrayDeque<() -> Unit>()
    private val writes = mutableListOf<File>()
    private var refreshes = 0

    private fun page(root: File) =
        GitWorkQueue<File>(
            root,
            submit = { work, complete -> workers.addLast { complete(runCatching(work).getOrNull()) } },
            refresh = { refreshes++ },
        )

    private fun write(root: File): File = root.also { writes.add(it) }

    @Test
    fun `首次读取期间隐藏再显示会为新代际补一次刷新`() {
        var generation = 0
        val reads = mutableListOf<Int>()
        lateinit var queue: GitWorkQueue<File>

        fun refresh() {
            if (queue.beginRead()) reads += generation
        }
        queue = GitWorkQueue(File("A"), submit = { _, _ -> fail("不应写入") }, refresh = ::refresh)
        refresh()
        generation++
        repeat(2) { refresh() }
        assertEquals(listOf(0), reads)

        // 旧代际的结果会被 GitPage 丢弃，不能让新代际一直等它。
        queue.endRead()
        assertEquals(listOf(0, 1), reads)
        assertTrue(queue.busy)
        queue.endRead()
        assertFalse(queue.busy)
        assertEquals(2, reads.size)
    }

    @Test
    fun `写入抛错仍通知失败并排空后续写再刷新`() {
        val a = page(File("A"))
        var failures = 0
        a.enqueue({ error("写入失败") }) {
            assertNull(it)
            failures++
            assertFalse(a.beginRead())
        }
        a.enqueue(::write) { assertEquals(File("A"), it) }

        workers.removeFirst().invoke()
        assertEquals(1, failures)
        assertEquals(0, refreshes)
        workers.removeFirst().invoke()
        assertEquals(listOf(File("A")), writes)
        assertEquals(1, refreshes)
        assertFalse(a.busy)
    }

    @Test
    fun `切根后旧页迟到的读不能启动排队的写`() {
        val a = page(File("A"))
        assertTrue(a.beginRead())
        a.enqueue(::write) { fail("旧页不应收到回调") }
        assertTrue(workers.isEmpty())
        assertFalse(a.beginRead())

        a.close()
        val b = page(File("B"))
        a.endRead()
        a.enqueue(::write) { fail("关闭后不能再入队") }
        assertTrue(workers.isEmpty())
        assertEquals(0, refreshes)

        b.enqueue(::write) { assertEquals(File("B"), it) }
        workers.removeFirst().invoke()
        assertEquals(listOf(File("B")), writes)
    }

    @Test
    fun `已经提交到线程池但尚未执行的写也会取消`() {
        val a = page(File("A"))
        a.enqueue(::write) { fail("旧页不应收到回调") }
        a.close()
        workers.removeFirst().invoke()
        assertTrue(writes.isEmpty())
    }

    @Test
    fun `读后串行写始终使用原始目录并只补一次刷新`() {
        var root = File("A")
        val a = page(root)
        assertTrue(a.beginRead())
        repeat(2) { a.enqueue(::write) { assertFalse(a.beginRead()) } }
        a.endRead()
        root = File("B")
        assertEquals(1, workers.size)
        workers.removeFirst().invoke()
        assertEquals(0, refreshes)
        workers.removeFirst().invoke()
        assertFalse(a.busy)
        assertEquals(listOf(File("A"), File("A")), writes)
        assertFalse(root in writes)
        assertEquals(1, refreshes)
    }
}
