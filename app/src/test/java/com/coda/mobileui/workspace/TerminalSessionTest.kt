package com.coda.mobileui.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
    fun `写入失败不能报告送达或丢掉进程所有权`() {
        val session = TerminalSession()
        val shell = Shell(failFlush = true)
        session.start { shell }
        assertFalse(session.write("输入"))
        session.close()
        shell.assertReleased()
        assertFalse(session.write("关闭后"))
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
        output: String? = null,
    ) : Process() {
        val reading = CountDownLatch(1)
        private val exited = CountDownLatch(1)
        private var closedStreams = 0
        private val stdin =
            object : ByteArrayOutputStream() {
                override fun flush() {
                    if (failFlush) throw IOException("写入失败")
                }

                override fun close() {
                    closedStreams++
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
                }
            }

        private val stdout = output?.byteInputStream() ?: pipe()
        private val stderr = pipe()

        override fun getInputStream(): InputStream = stdout

        override fun getErrorStream(): InputStream = stderr

        override fun getOutputStream(): ByteArrayOutputStream = stdin

        override fun destroy() = Unit

        override fun destroyForcibly(): Process = apply { exited.countDown() }

        override fun waitFor(): Int {
            exited.await()
            return 0
        }

        override fun exitValue(): Int = if (exited.count == 0L) 0 else throw IllegalThreadStateException()

        fun assertReleased() {
            assertFalse(isAlive)
            assertEquals(3, closedStreams)
        }
    }
}
