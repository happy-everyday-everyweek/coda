package com.coda.mobileui.workspace

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class TerminalSessionTest {
    @Test
    fun `异步切根完成后旧菜单和刷新动画都不能重开会话`() {
        val a = TerminalLifecycle()
        val first = Shell()
        checkNotNull(a.open()).start { first }
        // 等待保存或确认切根时，菜单或动画仍然持有 A 页。
        val restart = { a.open(restart = true) }
        a.close()
        first.assertReleased()

        val b = TerminalLifecycle()
        val second = Shell()
        checkNotNull(b.open()).start { second }
        assertNull(restart())
        assertNull(a.open())
        assertNull(a.current)
        assertTrue(second.isAlive)
        b.close()
        second.assertReleased()
    }

    @Test
    fun `重开时旧读线程和迟到的泵不能占用或吞掉新会话首块输出`() {
        val page = TerminalLifecycle()
        val old = checkNotNull(page.open())
        val first = Shell()
        old.start { first }
        assertTrue(old.bufferOutput("旧输出"))
        val current = checkNotNull(page.open(restart = true))
        first.assertReleased()
        assertFalse(old.bufferOutput("迟到的旧输出"))
        assertTrue(current.bufferOutput("首块"))
        assertEquals("", old.takeOutput())
        assertFalse(current.bufferOutput("次块"))
        assertEquals("首块次块", current.takeOutput())
        assertTrue(current.bufferOutput("下一批"))
        page.close()
    }

    @Test
    fun `输出限长不保留被截断的半个代理对`() {
        val session = TerminalSession()
        val tail = "x".repeat(65_535)
        assertTrue(session.bufferOutput("😀$tail"))
        assertEquals(tail, session.takeOutput())
    }

    @Test
    fun `连续输出溢出只保留完整的最新字符且只唤醒一次`() {
        val session = TerminalSession()
        assertTrue(session.bufferOutput("旧输出"))
        repeat(128) { assertFalse(session.bufferOutput("ab".repeat(1024))) }
        assertFalse(session.bufferOutput("😀"))
        assertFalse(session.bufferOutput("末".repeat(65_535)))
        assertEquals("末".repeat(65_535), session.takeOutput())
        assertTrue(session.bufferOutput("新输出"))
        assertEquals("新输出", session.takeOutput())
        assertTrue(session.bufferOutput("\uD83D"))
        assertFalse(session.bufferOutput("\uDE00" + "x".repeat(65_535)))
        assertEquals("x".repeat(65_535), session.takeOutput())
    }

    @Test
    fun `管道和销毁阻塞时入队与关闭仍能返回且排队有界`() {
        val session = TerminalSession()
        val writing = CountDownLatch(1)
        val release = Semaphore(0)
        lateinit var writer: Thread
        val shell =
            Shell(
                onFlush = {
                    writer = Thread.currentThread()
                    writing.countDown()
                    release.acquireUninterruptibly()
                },
                onDestroy = { release.acquireUninterruptibly() },
            )
        session.start { shell }
        val results = AtomicInteger()
        val caller =
            FutureTask {
                assertTrue(session.enqueue("😀") { results.incrementAndGet() })
                assertTrue(writing.await(5, TimeUnit.SECONDS))
                // UTF-16 长度没超限，但算上正在阻塞的 4 字节就超过了字节预算。
                assertFalse(session.enqueue("😀".repeat(TerminalSession.MAX_INPUT_BYTES / 4)) {})
                repeat(TerminalSession.MAX_QUEUED_WRITES) {
                    assertTrue(session.enqueue("a") { results.incrementAndGet() })
                }
                assertFalse(session.enqueue("\n") {})
                session.close()
                assertNull(session.process)
                assertFalse(session.enqueue("关闭后") {})
            }
        thread(isDaemon = true) { caller.run() }
        try {
            caller.get(5, TimeUnit.SECONDS)
        } finally {
            release.release(2)
            session.close()
        }
        writer.join(5000)
        assertFalse(writer.isAlive)
        shell.assertReleased()
        assertEquals(0, results.get())
        assertEquals("😀", shell.getOutputStream().toString("UTF-8"))
    }

    @Test
    fun `命令粘贴和控制键按入队顺序以完整 UTF8 写入并确认`() {
        val shell = Shell()
        val inputs = listOf("cd /tmp\n", "echo 中文😀𠮷", "\u001b[D", "\u0003", "\n")
        val done = CountDownLatch(inputs.size)
        val sent = mutableListOf<String>()
        TerminalSession().use { session ->
            assertFalse(session.enqueue("尚未启动") {})
            session.start { shell }
            for (input in inputs) {
                val accepted =
                    session.enqueue(input) { success ->
                        if (success) sent += input
                        done.countDown()
                    }
                assertTrue(accepted)
            }
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals(inputs, sent)
            assertArrayEquals(inputs.joinToString("").toByteArray(), shell.getOutputStream().toByteArray())
            assertEquals(inputs.size, shell.flushes.get())
        }
        shell.assertReleased()
    }

    @Test
    fun `写入失败只报一次并停止后续命令但不丢掉进程所有权`() {
        val session = TerminalSession()
        val release = CountDownLatch(1)
        val shell = Shell(failFlush = true, onFlush = { check(release.await(5, TimeUnit.SECONDS)) })
        val done = CountDownLatch(1)
        val results = mutableListOf<Boolean>()
        session.start { shell }
        try {
            assertTrue(
                session.enqueue("输入") {
                    results += it
                    done.countDown()
                },
            )
            assertTrue(session.enqueue("\n") { results += it })
            release.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertFalse(session.enqueue("失败后") {})
            assertEquals(shell, session.process)
            assertEquals(listOf(false), results)
            assertEquals("输入", shell.getOutputStream().toString("UTF-8"))
        } finally {
            release.countDown()
            session.close()
        }
        shell.assertReleased()
    }

    @Test
    fun `启动中退出即使没有主线程回调也会回收迟到的进程`() {
        val session = TerminalSession()
        val shell = Shell()
        session.start {
            // 模拟 builder.start 尚未返回时 Activity 已销毁。
            session.close()
            shell
        }
        assertNull(session.process)
        shell.assertReleased()
    }

    @Test
    fun `启动成功但主线程回调被丢弃时所有者仍能释放进程`() {
        val session = TerminalSession()
        val shell = Shell()
        session.start { shell }
        session.close()
        session.close()
        assertNull(session.process)
        shell.assertReleased()
    }

    @Test
    fun `退出后尚未开始的任务不会启动进程`() {
        val session = TerminalSession()
        session.close()
        session.start { error("不应启动 shell") }
    }

    @Test
    fun `运行中退出会停止进程并唤醒阻塞的读取线程`() {
        val session = TerminalSession()
        val shell = Shell()
        session.start { shell }
        val reader = thread(isDaemon = true) { shell.inputStream.read() }
        try {
            assertTrue(shell.reading.await(5, TimeUnit.SECONDS))
        } finally {
            session.close()
        }
        reader.join(5000)
        assertFalse(reader.isAlive)
        assertNull(session.process)
        shell.assertReleased()
    }

    // 模拟忽略普通 destroy 的交互式 shell，无需依赖宿主系统安装 bash。
    internal class Shell(
        failFlush: Boolean = false,
        onFlush: () -> Unit = {},
        private val onDestroy: () -> Unit = {},
        output: InputStream? = null,
    ) : Process() {
        val reading = CountDownLatch(1)
        val flushes = AtomicInteger()
        private val exited = CountDownLatch(1)
        private val released = CountDownLatch(3)
        private var closedStreams = 0
        private val stdin =
            object : ByteArrayOutputStream() {
                override fun flush() {
                    flushes.incrementAndGet()
                    onFlush()
                    if (failFlush) throw IOException("写入失败")
                }

                override fun close() {
                    closedStreams++
                    released.countDown()
                }
            }

        private fun pipe() =
            object : InputStream() {
                override fun read(): Int {
                    reading.countDown()
                    exited.await()
                    return -1
                }

                override fun close() {
                    closedStreams++
                    released.countDown()
                }
            }

        private val stdout = output ?: pipe()
        private val stderr = pipe()

        override fun getInputStream(): InputStream = stdout

        override fun getErrorStream(): InputStream = stderr

        override fun getOutputStream(): ByteArrayOutputStream = stdin

        override fun destroy() = onDestroy()

        override fun destroyForcibly(): Process = apply { exited.countDown() }

        override fun waitFor(): Int {
            exited.await()
            return 0
        }

        override fun exitValue(): Int = if (exited.count == 0L) 0 else throw IllegalThreadStateException()

        fun assertReleased() {
            assertTrue(released.await(5, TimeUnit.SECONDS))
            assertFalse(isAlive)
            assertEquals(3, closedStreams)
        }
    }
}
