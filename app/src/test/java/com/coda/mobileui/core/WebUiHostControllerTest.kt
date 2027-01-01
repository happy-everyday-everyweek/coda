package com.coda.mobileui.core

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStreamWriter
import java.net.Socket
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 走真实 HTTP 分派、控制器及 RPC 队列，仅把 socket 和已就绪的子进程换成内存流。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WebUiHostControllerTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val controller get() = ZController.get(ctx)
    private val main get() = shadowOf(Looper.getMainLooper())
    private val pipe = ByteArrayOutputStream()
    private val writes =
        object : ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, LinkedBlockingQueue()) {
            var submittedOn: Looper? = null

            override fun execute(command: Runnable) {
                submittedOn = Looper.myLooper()
                super.execute(command)
            }
        }

    private fun Any.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }

    @Before
    fun install() {
        val process =
            object : Process() {
                override fun getOutputStream() = pipe

                override fun getInputStream() = ByteArrayInputStream(byteArrayOf())

                override fun getErrorStream() = inputStream

                override fun isAlive() = true

                override fun exitValue() = throw IllegalThreadStateException()

                override fun waitFor() = 0

                override fun destroy() = Unit
            }
        with(controller.runtime) {
            field("process").set(this, process)
            field("writer").set(this, OutputStreamWriter(pipe))
        }
        with(WebUiHost) {
            field("accessToken").set(this, "test")
            field("connPool").set(this, writes)
            (field("running").get(this) as AtomicBoolean).set(true)
        }
    }

    @After
    fun cleanup() {
        WebUiHost.stop()
        with(controller.runtime) {
            field("process").set(this, null)
            stopCore()
        }
    }

    private fun frames(method: String): List<JSONObject> {
        val runtime = controller.runtime
        // 首次 RPC 之前写队列尚未创建，正好验证 HTTP 线程没有抢跑。
        val queue = runtime.field("writeQueue").get(runtime) as ThreadPoolExecutor?
        queue?.submit {}?.get(5, TimeUnit.SECONDS)
        return pipe
            .toString()
            .lineSequence()
            .filter { it.isNotBlank() }
            .map { JSONObject(it) }
            .filter { it.getString("method") == method }
            .toList()
    }

    private fun reply(
        frame: JSONObject,
        session: String? = null,
        status: String = "idle",
    ) {
        val body = JSONObject()
        if (session != null) {
            val selection = JSONObject().put("providerId", "provider").put("modelId", "model-$session")
            body.put("session", JSONObject().put("sessionId", session).put("status", status))
            body.put("messages", JSONArray())
            body.put("settings", JSONObject().put("model", JSONObject().put("current", selection)))
        }
        val response = JSONObject().put("id", frame.get("id")).put("result", body)
        CoreRuntime::class.java.getDeclaredMethod("handleFrame", JSONObject::class.java).apply {
            isAccessible = true
            invoke(controller.runtime, response)
        }
    }

    private fun post(
        path: String,
        body: String = "",
    ): FutureTask<String> {
        val request = "POST /api/$path HTTP/1.1\r\nAuthorization: Bearer test\r\nContent-Length: ${body.length}\r\n\r\n$body"
        val output = ByteArrayOutputStream()
        val response =
            FutureTask {
                check(Looper.myLooper() != Looper.getMainLooper())
                output.toString()
            }
        val socket =
            object : Socket() {
                override fun setSoTimeout(timeout: Int) = Unit

                override fun getInputStream() = request.byteInputStream()

                override fun getOutputStream() = output

                override fun close() = response.run()
            }
        val worker =
            FutureTask {
                WebUiHost::class.java.getDeclaredMethod("handle", Socket::class.java, Context::class.java).apply {
                    isAccessible = true
                    invoke(WebUiHost, socket, ctx)
                }
            }
        Thread(worker).start()
        worker.get(5, TimeUnit.SECONDS)
        assertFalse(response.isDone)
        return response
    }

    @Test
    fun `late hot web open B cannot retire the subsequent UI lease C`() {
        val response = post("session/open/B")
        assertTrue(frames("session/read").isEmpty())
        main.idle()
        val b = frames("session/read").single()
        var openedOn: Looper? = null
        controller.openSession("C") { if (it) openedOn = Looper.myLooper() }
        reply(frames("session/read").last(), "C")
        main.idle()
        assertSame(Looper.getMainLooper(), openedOn)
        val lease = controller.field("subscriptionLease")
        val c = checkNotNull(lease.get(controller))
        reply(b, "B")
        main.idle()
        assertTrue(response.get(5, TimeUnit.SECONDS).startsWith("HTTP/1.1 502"))
        assertSame(Looper.getMainLooper(), writes.submittedOn)
        assertEquals("C", controller.currentSessionId)
        assertSame(c, lease.get(controller))
    }

    @Test
    fun `send commits A and its model in one main task before queued switch to B`() {
        controller.openSession("A", null)
        reply(frames("session/read").single(), "A")
        main.idle()
        val response = post("send", """{"text":"hello"}""")
        assertTrue(frames("session/send").isEmpty())
        // openSession 在发起时就撤销 A 的租约。把切换本身排在 send 后，拆成两次派发就会丢失 A。
        Handler(Looper.getMainLooper()).post { controller.openSession("B", null) }
        main.idle()
        reply(frames("session/read").last(), "B")
        main.idle()
        assertEquals("B", controller.currentSessionId)
        assertEquals("model-B", controller.currentModel?.second)
        val send = frames("session/send").single()
        val params = send.getJSONObject("params")
        assertEquals("A", params.getString("sessionId"))
        assertEquals("model-A", params.getJSONObject("modelSelection").getString("modelId"))
        reply(send)
        main.idle()
        assertTrue(response.get(5, TimeUnit.SECONDS).contains("\"ok\":true"))
        assertSame(Looper.getMainLooper(), writes.submittedOn)
        assertFalse(controller.running)
    }

    @Test
    fun `send cannot use retired A or drift to B when the switch is already pending`() {
        controller.openSession("A", null)
        reply(frames("session/read").single(), "A")
        main.idle()
        controller.openSession("B", null)
        val b = frames("session/read").last()
        assertEquals("A", controller.currentSessionId)
        assertFalse(controller.hasLiveOwner)
        val response = post("send", """{"text":"hello"}""")
        assertTrue(frames("session/send").isEmpty())
        reply(b, "B")
        main.idle()
        val result = response.get(5, TimeUnit.SECONDS)
        assertTrue(result.startsWith("HTTP/1.1 502"))
        assertTrue(result.contains("会话未就绪或已切换"))
        assertSame(Looper.getMainLooper(), writes.submittedOn)
        assertTrue(frames("session/send").isEmpty())
        assertEquals("B", controller.currentSessionId)
        assertTrue(controller.hasLiveOwner)
        assertFalse(controller.running)
    }

    @Test
    fun `startup failure settles new and open with safe 503s without session frames`() {
        val runtime = controller.runtime
        runtime.field("process").set(runtime, null)
        runtime.field("starting").setBoolean(runtime, true)
        val create = post("session/new")
        val open = post("session/open/A")
        main.idle()
        assertEquals(2, (runtime.field("startObservers").get(runtime) as List<*>).size)
        assertTrue(frames("session/create").isEmpty())
        assertTrue(frames("session/read").isEmpty())
        CoreRuntime::class.java.getDeclaredMethod("finishStart", Long::class.javaPrimitiveType, Throwable::class.java).apply {
            isAccessible = true
            invoke(runtime, runtime.generation, IllegalStateException("internal path /private/kernel failure"))
        }
        main.idle()
        for ((response, expected) in listOf(create to "新建会话失败", open to "打开会话失败")) {
            val body = response.get(5, TimeUnit.SECONDS)
            assertTrue(body.startsWith("HTTP/1.1 503"))
            assertEquals(expected, JSONObject(body.substringAfter("\r\n\r\n")).getString("error"))
            assertFalse(body.contains("/private/kernel"))
        }
        assertTrue(frames("session/create").isEmpty())
        assertTrue(frames("session/read").isEmpty())
    }

    @Test
    fun `stop queues on main and remains idempotent`() {
        controller.openSession("A", null)
        reply(frames("session/read").single(), "A", status = "running")
        main.idle()
        val response = post("stop")
        assertTrue(frames("session/stop").isEmpty())
        main.idle()
        reply(frames("session/stop").single())
        main.idle()
        assertTrue(response.get(5, TimeUnit.SECONDS).contains("\"stopped\":true"))
        val again = post("stop")
        main.idle()
        assertTrue(again.get(5, TimeUnit.SECONDS).contains("\"stopped\":false"))
        assertEquals(1, frames("session/stop").size)
    }
}
