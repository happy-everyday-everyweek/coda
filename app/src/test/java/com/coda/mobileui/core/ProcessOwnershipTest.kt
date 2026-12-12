package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 网关进程的所有权认领（#940）。
 *
 * 失败路径原来在 stateLock 外裸写 `process = null` / `ready = false`，catch 里也裸读
 * `process` 再 terminate。于是 stop() 和失败路径可以都读到同一个引用、各自终止一次，
 * 把同一个子进程杀两遍；也可能在 stop() 刚认领后把字段抹成 null，留下孤儿进程。
 *
 * 这里断言的是收口后的规则：只有「字段仍指向它」的那一方拿到非 null 并负责终止，
 * 其余并发方一律拿到 null。
 */
class ProcessOwnershipTest {
    /** 只用来占位的进程替身：本测试只关心身份比对，不真的杀进程。 */
    private class FakeProcess : Process() {
        override fun getOutputStream() = throw UnsupportedOperationException()

        override fun getInputStream() = throw UnsupportedOperationException()

        override fun getErrorStream() = throw UnsupportedOperationException()

        override fun waitFor(): Int = 0

        override fun waitFor(
            timeout: Long,
            unit: TimeUnit,
        ): Boolean = true

        override fun exitValue(): Int = 0

        override fun destroy() = Unit
    }

    /**
     * 复现生产代码的「判定 + 清字段」临界区：认领成功者返回被认领的进程。
     * 用一把锁把两步合起来，正是 WorkBuddyGateway.claimLocked 的形态。
     */
    private class Slot(
        private var owner: Process?,
    ) {
        private val lock = Any()

        fun claim(expected: Process?): Process? =
            synchronized(lock) {
                val claimed = ProcessOwnership.claim(owner, expected) ?: return null
                owner = null
                claimed
            }

        fun current(): Process? = synchronized(lock) { owner }
    }

    @Test
    fun `字段指向该进程时可以认领`() {
        val proc = FakeProcess()
        assertSame(proc, ProcessOwnership.claim(current = proc, expected = proc))
    }

    @Test
    fun `字段已被别人清空时认领失败`() {
        val proc = FakeProcess()
        assertNull("字段已清空，说明另一方已认领，这里不能再杀一次", ProcessOwnership.claim(current = null, expected = proc))
    }

    @Test
    fun `字段已换成新进程时不会误认领旧进程`() {
        val old = FakeProcess()
        val fresh = FakeProcess()
        assertNull("字段属于新进程，旧路径不能终止它，也不能把它抹掉", ProcessOwnership.claim(current = fresh, expected = old))
    }

    @Test
    fun `没有期望进程时认领失败`() {
        assertNull(ProcessOwnership.claim(current = FakeProcess(), expected = null))
        assertNull(ProcessOwnership.claim(current = null, expected = null))
    }

    @Test
    fun `同一进程并发认领只有一个赢家`() {
        val proc = FakeProcess()
        repeat(200) { round ->
            val slot = Slot(proc)
            val winners = AtomicInteger(0)
            val start = CountDownLatch(2)
            val done = CountDownLatch(2)
            repeat(2) {
                Thread {
                    start.countDown()
                    start.await(5, TimeUnit.SECONDS)
                    if (slot.claim(proc) != null) winners.incrementAndGet()
                    done.countDown()
                }.start()
            }
            assertTrue("第 $round 轮并发认领没有在 10s 内结束", done.await(10, TimeUnit.SECONDS))
            assertEquals("第 $round 轮出现多个认领者，会重复终止同一进程", 1, winners.get())
            assertNull("认领后字段必须已清空", slot.current())
        }
    }

    @Test
    fun `stop 与失败路径同时清理时只有一方终止`() {
        val proc = FakeProcess()
        val slot = Slot(proc)
        val terminated = AtomicInteger(0)
        val start = CountDownLatch(2)
        val done = CountDownLatch(2)
        // 两路都按生产代码的顺序：先认领，拿到非 null 才终止。
        repeat(2) {
            Thread {
                start.countDown()
                start.await(5, TimeUnit.SECONDS)
                slot.claim(proc)?.let { terminated.incrementAndGet() }
                done.countDown()
            }.start()
        }
        assertTrue("并发清理没有在 10s 内结束", done.await(10, TimeUnit.SECONDS))
        assertEquals("同一个进程只能被终止一次", 1, terminated.get())
    }
}
