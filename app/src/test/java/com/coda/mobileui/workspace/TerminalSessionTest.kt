package com.coda.mobileui.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class TerminalSessionTest {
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
    private class Shell : Process() {
        val reading = CountDownLatch(1)
        private val exited = CountDownLatch(1)
        private var closedStreams = 0
        private val stdin =
            object : ByteArrayOutputStream() {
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

        private val stdout = pipe()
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
