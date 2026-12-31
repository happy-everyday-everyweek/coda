package com.coda.mobileui.workspace

import android.os.Handler
import android.os.Looper
import android.os.Message
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class TerminalPageTest {
    private lateinit var page: TerminalPage
    private lateinit var output: PipedOutputStream
    private val posted = LinkedBlockingQueue<Runnable>()
    private val lines get() = ReflectionHelpers.getField<StringBuilder>(page, "lines").toString()
    private val attached get() = ReflectionHelpers.getField<TerminalSession?>(page, "attached")
    private val echo get() = ReflectionHelpers.getField<StringBuilder>(page, "echo").toString()

    // 按签名查找，避免枚举页面全部方法时加载 Content 参数里的 LayerBackdrop。
    private val type = TerminalPage::class.java
    private val lookup = MethodHandles.privateLookupIn(type, MethodHandles.lookup())
    private val attachReader = lookup.findVirtual(type, "attach", MethodType.methodType(Void.TYPE, TerminalSession::class.java))
    private val typeText = lookup.findVirtual(type, "typeText", MethodType.methodType(Void.TYPE, String::class.java))
    private val appendChunk = lookup.findVirtual(type, "appendChunk", MethodType.methodType(Void.TYPE, String::class.java))
    private val statusText = lookup.findVirtual(type, "getStatusText", MethodType.methodType(String::class.java))

    @Before
    fun setUp() {
        val host = Robolectric.buildActivity(WorkspaceActivity::class.java).get()
        ReflectionHelpers.setField(host, "root", host.cacheDir)
        page = TerminalPage(host, JSONObject())
        // 扣住读写线程投递的真实回调；主线程的延迟渲染仍交给 Robolectric。
        val main =
            object : Handler(Looper.getMainLooper()) {
                override fun sendMessageAtTime(
                    msg: Message,
                    uptimeMillis: Long,
                ): Boolean {
                    if (Looper.myLooper() === looper) return super.sendMessageAtTime(msg, uptimeMillis)
                    return posted.offer(checkNotNull(msg.callback))
                }
            }
        ReflectionHelpers.setField(page, "main", main)
    }

    @After
    fun close() {
        page.onClosed()
        if (::output.isInitialized) output.close()
    }

    private fun nextCallback() = checkNotNull(posted.poll(5, TimeUnit.SECONDS))

    private fun attach(onFlush: () -> Unit = {}): TerminalSession {
        val lifecycle = ReflectionHelpers.getField<TerminalLifecycle>(page, "lifecycle")
        val owner = checkNotNull(lifecycle.open(restart = true))
        page.onMenuItem("清屏")
        output = PipedOutputStream()
        var prime = true
        val shell =
            TerminalSessionTest.Shell(
                output = PipedInputStream(output),
                onFlush = { if (prime) prime = false else onFlush() },
            )
        owner.start { shell }
        attachReader.invokeWithArguments(page, owner)
        nextCallback().run() // primeDirectory 的写入确认，不应有本地回显。
        return owner
    }

    private fun emit(text: String) {
        output.write(text.toByteArray())
        output.flush()
    }

    @Test
    fun clearHistoryPreservesConfirmedAndQueuedCodePointsAndBackspaces() {
        val shell = attach().process as TerminalSessionTest.Shell
        shell.getOutputStream().reset()
        typeText.invokeWithArguments(page, "中𠮷")
        nextCallback().run()
        page.onMenuItem("清屏")
        assertEquals("中𠮷", echo)
        typeText.invokeWithArguments(page, "\u007f😀")
        val flushed = nextCallback()
        page.onMenuItem("清屏")
        typeText.invokeWithArguments(page, "\u007f\u007f\u007fX\n")
        flushed.run()
        assertEquals("中😀", echo)
        nextCallback().run()
        assertEquals("› X\n", lines)
        assertEquals("中𠮷\u007f😀\u007f\u007fX\n", shell.getOutputStream().toString("UTF-8"))
    }

    @Test
    fun clearWhileWritingHidesOldHistoryButExplicitEraseUsesTheSameFifo() {
        val release = CountDownLatch(1)
        val shell = attach { check(release.await(5, TimeUnit.SECONDS)) }.process as TerminalSessionTest.Shell
        shell.getOutputStream().reset()
        try {
            typeText.invokeWithArguments(page, "old\n中😀")
            page.onMenuItem("清屏")
            page.onMenuItem("清空输入")
            typeText.invokeWithArguments(page, "fresh\n")
        } finally {
            release.countDown()
        }
        nextCallback().run()
        assertEquals("", lines)
        assertEquals("中😀", echo)
        nextCallback().run()
        assertEquals("", echo)
        nextCallback().run()
        assertEquals("› fresh\n", lines)
        assertEquals("old\n中😀\u007f\u007ffresh\n", shell.getOutputStream().toString("UTF-8"))
    }

    @Test
    fun shortLineBurstKeepsCompleteRowsAndFiltersSplitShellWarnings() {
        val burst = "a\n".repeat(24_000)
        appendChunk.invokeWithArguments(page, "首行\nbash: no job con")
        appendChunk.invokeWithArguments(page, "trol in this shell\n${burst}末尾\uD83D")
        appendChunk.invokeWithArguments(page, "\uDE00\n")
        assertEquals("首行\n${burst}末尾😀\n", lines)
    }

    @Test
    fun historyClearDiscardsBufferedOutputButNotNewOutputAndResetsTruncationNotice() {
        attach()
        emit("old\n")
        val pump = nextCallback()
        page.onMenuItem("清屏")
        pump.run()
        assertEquals("", lines)
        val tail = "😀" + "x".repeat(32_767)
        repeat(2) {
            page.onMenuItem("清屏")
            appendChunk.invokeWithArguments(page, tail)
            assertEquals("x".repeat(32_767), ReflectionHelpers.getField<StringBuilder>(page, "pending").toString())
            appendChunk.invokeWithArguments(page, tail)
            assertEquals("…（输出过多，已丢弃较早内容）\n", lines)
        }
        emit("\nnew\n")
        nextCallback().run()
        assertTrue(lines.endsWith("\nnew\n"))
    }

    @Test
    fun hiddenTabBoundsOutputWithoutPublishingOrCopyingAndResyncsWhenShown() {
        attach()
        page.onShown()
        page.onMenuItem("清屏")
        page.onHidden()
        val cached = ReflectionHelpers.getField<String>(page, "bodyCache")
        // 截断位置正好落在代理对中间。
        appendChunk.invokeWithArguments(page, "aa😀" + "a".repeat(59_997) + "\n")
        appendChunk.invokeWithArguments(page, "b".repeat(59_998) + "\n")
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        assertSame(cached, ReflectionHelpers.getField<String>(page, "bodyCache"))
        assertFalse(ReflectionHelpers.getField<Boolean>(page, "refreshScheduled"))
        assertTrue(lines.length <= 120_002)
        assertTrue(lines.none { it.isLowSurrogate() || it.isHighSurrogate() })
        assertTrue(lines.endsWith("b".repeat(59_998) + "\n"))
        page.onShown()
        assertEquals(lines, ReflectionHelpers.getField<String>(page, "bodyCache"))
    }

    @Test
    fun interleavedOutputWaitsForPasteAndFollowingKeyToFlush() {
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        attach {
            writing.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        val before = lines
        val command = "echo " + "😀𠮷".repeat(2048)
        try {
            typeText.invokeWithArguments(page, "$command\necho two")
            assertTrue(writing.await(5, TimeUnit.SECONDS))
            typeText.invokeWithArguments(page, "\n")
            emit("shell 😀\n")
            nextCallback().run()
            assertEquals(before, lines)
        } finally {
            release.countDown()
        }
        nextCallback().run()
        assertEquals("$before› $command\n", lines)
        nextCallback().run()
        assertEquals("$before› $command\n› echo two\nshell 😀\n", lines)
    }

    @Test
    fun quickExitRetainsSuccessfulEchoBeforeOutputAndEndedStatus() {
        val release = CountDownLatch(1)
        val owner = attach { check(release.await(5, TimeUnit.SECONDS)) }
        val before = lines
        typeText.invokeWithArguments(page, "printf ok; exit\n")
        emit("ok")
        output.close()
        val pump = nextCallback()
        val eof = nextCallback()
        release.countDown()
        val flushed = nextCallback()
        pump.run()
        eof.run()
        assertSame(owner, attached)
        assertNull(statusText.invokeWithArguments(page))
        assertEquals(before, lines)
        flushed.run()
        assertEquals("$before› printf ok; exit\nok\n会话已结束。\n", lines)
        assertNull(attached)
        assertEquals("会话已结束", statusText.invokeWithArguments(page))
    }

    @Test
    fun failedFlushCancelsTheQueueAndReleasesOutputAndEofOnce() {
        val release = CountDownLatch(1)
        attach {
            check(release.await(5, TimeUnit.SECONDS))
            throw IOException("failed")
        }
        val before = lines
        try {
            typeText.invokeWithArguments(page, "failed\n")
            typeText.invokeWithArguments(page, "cancelled\n")
            emit("error\n")
            output.close()
            nextCallback().run()
            nextCallback().run()
            assertEquals(before, lines)
        } finally {
            release.countDown()
        }
        nextCallback().run()
        assertEquals("${before}写入失败，已取消排队中的输入，请重开会话。\nerror\n会话已结束。\n", lines)
        assertNull(attached)
    }

    @Test
    fun restartIgnoresQueuedOutputAndEofFromClosedReader() {
        val old = attach()
        typeText.invokeWithArguments(page, "old command\n")
        val lateWrite = nextCallback()
        emit("旧输出\n")
        output.close()
        val latePump = nextCallback()
        val lateEof = nextCallback()
        val current = attach()
        emit("新输出\n")
        output.close()
        val pump = nextCallback()
        val eof = nextCallback()
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        val before = lines
        assertNull(old.process)
        assertFalse(old.bufferOutput("迟到的旧输出"))
        latePump.run()
        // 即使旧缓存已清空，也不能往新页面送空块触发刷新。
        assertFalse(ReflectionHelpers.getField<Boolean>(page, "refreshScheduled"))
        lateEof.run()
        lateWrite.run()
        assertSame(current, attached)
        assertNull(statusText.invokeWithArguments(page))
        assertEquals(before, lines)

        pump.run()
        assertEquals(before + "新输出\n", lines)
        eof.run()
        assertNull(attached)
        assertEquals("会话已结束", statusText.invokeWithArguments(page))
    }
}
