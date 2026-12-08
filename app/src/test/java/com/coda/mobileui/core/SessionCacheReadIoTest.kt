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
}
