package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 缓存读取执行器的纪律（#856）。
 *
 * 之前两条缓存读取路径各自 `Thread { ... }.start()`：快速连点会话、或刷新连续失败时，
 * 每次读取都新建一条裸线程，线程数没有上界，并发读还会互相竞争着翻转 `cacheOnly`。
 * 收口到 [SessionCache.readIo] 的单线程后，验收是连续触发多次读取只产生一个工作线程。
 */
class SessionCacheReadIoTest {
    @Test
    fun `连续触发多次读取只使用一个工作线程`() {
        val n = 64
        val done = CountDownLatch(n)
        val workers = Collections.synchronizedSet(mutableSetOf<String>())
        val ran = AtomicInteger(0)
        val caller = Thread.currentThread().name
        repeat(n) {
            SessionCache.readIo.execute {
                ran.incrementAndGet()
                workers.add(Thread.currentThread().name)
                done.countDown()
            }
        }
        assertTrue("读取任务未在 10s 内全部跑完", done.await(10, TimeUnit.SECONDS))
        assertEquals("连续触发多次读取，任务没有全部执行", n, ran.get())
        assertNotEquals("读取任务被拉回提交线程执行", caller, workers.single())
        assertEquals(
            "连续触发多次读取产生了多个工作线程，线程数不受控",
            setOf("coda-session-cache-read"),
            workers,
        )
    }

    /**
     * 串行化本身，而不只是线程名。
     *
     * 只断言工作线程名挡不住「同一线程上任务重叠」这种回归，而 #856 要的正是读取
     * 自然串行化——并发读互相竞争着翻转 `cacheOnly` 是它点名的问题。这里用进出计数
     * 记录峰值并发：单线程执行器下必须恒为 1。
     */
    @Test
    fun `读取任务串行执行，不出现并发重叠`() {
        val n = 64
        val done = CountDownLatch(n)
        val inFlight = AtomicInteger(0)
        val peak = AtomicInteger(0)
        repeat(n) {
            SessionCache.readIo.execute {
                val now = inFlight.incrementAndGet()
                peak.updateAndGet { max -> maxOf(max, now) }
                // 刻意留出重叠窗口：真有并发，后来的任务会在这里观测到 inFlight > 1。
                Thread.sleep(1)
                inFlight.decrementAndGet()
                done.countDown()
            }
        }
        assertTrue("读取任务未在 10s 内全部跑完", done.await(10, TimeUnit.SECONDS))
        assertEquals("读取任务出现并发重叠，未串行化", 1, peak.get())
    }

    /**
     * 并发提交方也只有一个工作线程（#856 的真实触发场景）。
     *
     * 前两条用例都从**单一线程**提交，但 issue 说的是「快速连点会话、或刷新连续失败」——
     * 提交方本身是并发的。旧实现每条读路径各起一条裸线程，并发提交就会得到多条线程。
     * 这里让多个提交线程同时灌任务，断言：工作线程仍只有一个、全部执行、且仍串行。
     */
    @Test
    fun `并发提交仍只有一个工作线程且保持串行`() {
        val submitters = 8
        val perSubmitter = 16
        val total = submitters * perSubmitter
        val done = CountDownLatch(total)
        val start = CountDownLatch(1)
        val workers = Collections.synchronizedSet(mutableSetOf<String>())
        val ran = AtomicInteger(0)
        val inFlight = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val threads =
            (1..submitters).map {
                Thread {
                    start.await()
                    repeat(perSubmitter) {
                        SessionCache.readIo.execute {
                            val now = inFlight.incrementAndGet()
                            peak.updateAndGet { max -> maxOf(max, now) }
                            Thread.sleep(1)
                            inFlight.decrementAndGet()
                            workers.add(Thread.currentThread().name)
                            ran.incrementAndGet()
                            done.countDown()
                        }
                    }
                }
            }
        threads.forEach { it.start() }
        start.countDown()
        assertTrue("并发提交的读取任务未在 15s 内全部跑完", done.await(15, TimeUnit.SECONDS))
        threads.forEach { it.join(1000) }
        assertEquals("并发提交下有读取任务没有执行", total, ran.get())
        assertEquals(
            "并发提交产生了多个工作线程，线程数不受控",
            setOf("coda-session-cache-read"),
            workers,
        )
        assertEquals("并发提交下读取出现并发重叠，未串行化", 1, peak.get())
    }
}
