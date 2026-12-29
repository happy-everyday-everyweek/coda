package com.coda.mobileui.workspace

import android.os.Handler
import android.os.Looper
import android.os.Message
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class TerminalPageTest {
    @Test
    fun restartIgnoresQueuedOutputAndEofFromClosedReader() {
        val host = Robolectric.buildActivity(WorkspaceActivity::class.java).get()
        ReflectionHelpers.setField(host, "root", host.cacheDir)
        val page = TerminalPage(host, JSONObject())
        val lifecycle = ReflectionHelpers.getField<TerminalLifecycle>(page, "lifecycle")
        // 只扣住 reader 投递的真实回调；主线程的延迟渲染仍交给 Robolectric。
        val posted = LinkedBlockingQueue<Runnable>()
        val main =
            object : Handler(Looper.getMainLooper()) {
                override fun sendMessageAtTime(msg: Message, uptimeMillis: Long): Boolean {
                    if (Looper.myLooper() === looper) return super.sendMessageAtTime(msg, uptimeMillis)
                    return posted.offer(checkNotNull(msg.callback))
                }
            }
        ReflectionHelpers.setField(page, "main", main)

        fun nextCallback() = checkNotNull(posted.poll(5, TimeUnit.SECONDS))

        // 按签名查找，避免 JDK 17 枚举页面全部方法时加载 Content 参数里的 JDK 21 LayerBackdrop。
        val type = TerminalPage::class.java
        val lookup = MethodHandles.privateLookupIn(type, MethodHandles.lookup())
        val attachReader = lookup.findVirtual(type, "attach", MethodType.methodType(Void.TYPE, TerminalSession::class.java))
        val statusText = lookup.findVirtual(type, "getStatusText", MethodType.methodType(String::class.java))

        fun attach(output: String): TerminalSession {
            val owner = checkNotNull(lifecycle.open(restart = true))
            page.onMenuItem("清屏")
            owner.start { TerminalSessionTest.Shell(output = output) }
            attachReader.invokeWithArguments(page, owner)
            return owner
        }

        try {
            val old = attach("旧输出\n")
            val latePump = nextCallback()
            val lateEof = nextCallback()
            val current = attach("新输出\n")
            val pump = nextCallback()
            val eof = nextCallback()
            shadowOf(main.looper).idleFor(100, TimeUnit.MILLISECONDS)
            val lines = ReflectionHelpers.getField<StringBuilder>(page, "lines")
            val before = lines.toString()
            assertNull(old.process)
            assertFalse(old.bufferOutput("迟到的旧输出"))
            latePump.run()
            // 即使旧缓存已清空，也不能往新页面送空块触发刷新。
            assertFalse(ReflectionHelpers.getField<Boolean>(page, "refreshScheduled"))
            lateEof.run()
            assertSame(current, ReflectionHelpers.getField<TerminalSession>(page, "attached"))
            assertNull(statusText.invokeWithArguments(page))
            assertEquals(before, lines.toString())

            pump.run()
            assertEquals(before + "新输出\n", lines.toString())
            eof.run()
            assertNull(ReflectionHelpers.getField<TerminalSession?>(page, "attached"))
            assertEquals("会话已结束", statusText.invokeWithArguments(page))
        } finally {
            page.onClosed()
        }
    }
}
