package com.coda.mobileui.core

import android.app.Application
import android.content.Context
import android.os.Looper
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.coda.mobileui.SettingsChatImports
import com.coda.mobileui.SettingsStore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStreamWriter
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RuntimeGenerationTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val main get() = shadowOf(Looper.getMainLooper())

    private fun CoreRuntime.install(pipe: ByteArrayOutputStream) {
        CoreRuntime::class.java.getDeclaredField("writer").apply {
            isAccessible = true
            set(this@install, OutputStreamWriter(pipe))
        }
    }

    private fun CoreRuntime.drain() {
        val queue =
            CoreRuntime::class.java
                .getDeclaredField("writeQueue")
                .apply { isAccessible = true }
                .get(this) as ThreadPoolExecutor
        queue.submit {}.get(5, TimeUnit.SECONDS)
    }

    @Test
    fun `session create expires behind blocked flush even when the main timeout has not run`() {
        val runtime = CoreRuntime(ctx)
        val flushing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pipe =
            object : ByteArrayOutputStream() {
                override fun flush() {
                    flushing.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
            }
        runtime.install(pipe)
        val results = mutableListOf<Boolean>()
        try {
            val first = runtime.call("blocked", JSONObject())
            assertTrue(flushing.await(5, TimeUnit.SECONDS))
            val expired =
                runtime.call("session/create", JSONObject(), deadlineElapsedRealtimeMs = SystemClock.elapsedRealtime() + 100) { ok, _ ->
                    results += ok
                }
            val cancelled = runtime.call("session/create", JSONObject()) { ok, _ -> results += ok }
            assertEquals(CancelResult.CANCELLED_NOT_SENT, cancelled.cancel())
            assertEquals(CancelResult.ALREADY_ATTEMPTED, first.cancel())
            ShadowSystemClock.advanceBy(Duration.ofMillis(101))
            release.countDown()
            runtime.drain()
            assertFalse(pipe.toString().contains("session"))
            assertEquals(CancelResult.CANCELLED_NOT_SENT, expired.cancel())
            main.idle()
            assertEquals(listOf(false, false), results)
        } finally {
            release.countDown()
            runtime.stopCore()
        }
    }

    @Test
    fun `cancel competing with dequeue never reports not sent for an attempted frame`() {
        val runtime = CoreRuntime(ctx)
        val pipe = ByteArrayOutputStream()
        runtime.install(pipe)
        try {
            val expected =
                (1..100).filter { i ->
                    val handle = runtime.call("session/create", JSONObject().put("n", i))
                    val result = handle.cancel()
                    assertEquals(result, handle.cancelIfUnattempted())
                    result == CancelResult.ALREADY_ATTEMPTED
                }
            runtime.drain()
            val written =
                pipe
                    .toString()
                    .lineSequence()
                    .filter(
                        String::isNotEmpty,
                    ).map { JSONObject(it).getJSONObject("params").getInt("n") }
            assertEquals(expected, written.toList())
        } finally {
            runtime.stopCore()
        }
    }

    private fun controller() =
        ZController::class.java.getDeclaredConstructor(Context::class.java).run {
            isAccessible = true
            newInstance(ctx)
        }

    private fun CoreRuntime.receive(frame: JSONObject) {
        CoreRuntime::class.java.getDeclaredMethod("handleFrame", JSONObject::class.java).apply {
            isAccessible = true
            invoke(this@receive, frame)
        }
    }

    private fun CoreRuntime.pendingKeys() =
        CoreRuntime::class.java.getDeclaredField("pending").run {
            isAccessible = true
            (get(this@pendingKeys) as PendingRpc).keys
        }

    private fun until(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "condition did not settle" }
            Thread.yield()
        }
    }

    @Test
    fun `import pins the confirmed workspace for every create even after a root switch`() {
        val ctrl = controller()
        val requests = LinkedBlockingQueue<String>()
        val pipe =
            object : ByteArrayOutputStream() {
                override fun flush() {
                    requests.add(toString())
                    reset()
                }
            }
        ctrl.runtime.install(pipe)
        val store = SettingsStore.get(ctx)
        val previousRoot = store.workspaceRoot
        val rootA = File(ctx.cacheDir, "import-root-a").apply { mkdirs() }
        val rootB = File(ctx.cacheDir, "import-root-b").apply { mkdirs() }
        val token = ImportCancelToken()
        try {
            Workspaces.select(ctx, rootA.absolutePath)
            val destination = SettingsChatImports.Destination(ctrl)
            assertEquals(rootA.absolutePath, destination.workspacePath)
            for (root in listOf(rootA, rootB)) {
                Workspaces.select(ctx, root.absolutePath)
                assertEquals(root.absolutePath, ctrl.workspacePath())
                val task = FutureTask { destination.create(JSONObject(), token) }
                Thread(task).start()
                val request = JSONObject(checkNotNull(requests.poll(5, TimeUnit.SECONDS)))
                assertEquals("session/create", request.getString("method"))
                val workspace = request.getJSONObject("params").getJSONObject("workspace")
                assertEquals(destination.workspacePath, workspace.getString("workspacePath"))
                assertEquals(destination.workspacePath, workspace.getString("workspaceKey"))
                val session = JSONObject().put("sessionId", "imported-${root.name}")
                ctrl.runtime.receive(JSONObject().put("id", request.get("id")).put("result", JSONObject().put("session", session)))
                main.idle()
                assertEquals(ImportSessionOutcome.CREATED, task.get(5, TimeUnit.SECONDS))
            }
        } finally {
            token.cancel()
            store.workspaceRoot = previousRoot
            Workspaces::class.java.getDeclaredField("cachedRoot").apply {
                isAccessible = true
                set(Workspaces, null)
            }
            ctrl.runtime.stopCore()
        }
    }

    @Test
    fun `pre cancelled expired and pre interrupted imports never enter the queue`() {
        val ctrl = controller()
        val pipe = ByteArrayOutputStream()
        ctrl.runtime.install(pipe)
        val token = ImportCancelToken()
        token.cancel()
        token.cancel()
        try {
            assertTrue(token.isCancelled)
            assertEquals(ImportSessionOutcome.FAILED_NOT_SENT, ctrl.createImportedSessionDetailed(JSONObject(), cancelToken = token))
            assertFalse(ctrl.createImportedSession(JSONObject(), timeoutMs = 0L))
            Thread.currentThread().interrupt()
            val result = ctrl.createImportedSessionDetailed(JSONObject())
            assertTrue(Thread.interrupted())
            assertEquals(ImportSessionOutcome.FAILED_NOT_SENT, result)
            assertTrue(ctrl.runtime.pendingKeys().isEmpty())
            assertEquals(0, pipe.size())
        } finally {
            Thread.interrupted()
            ctrl.runtime.stopCore()
        }
    }

    @Test
    fun `cancelling queued import wakes waiter removes timer and prevents first write`() {
        val ctrl = controller()
        val release = CountDownLatch(1)
        val flushing = CountDownLatch(1)
        val pipe =
            object : ByteArrayOutputStream() {
                override fun flush() {
                    flushing.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
            }
        ctrl.runtime.install(pipe)
        val token = ImportCancelToken()
        try {
            ctrl.runtime.call("blocked", JSONObject())
            assertTrue(flushing.await(5, TimeUnit.SECONDS))
            val task = FutureTask { ctrl.createImportedSessionDetailed(JSONObject(), "/work", cancelToken = token) }
            Thread(task).start()
            until { ctrl.runtime.pendingKeys().isNotEmpty() }
            token.cancel()
            assertEquals(ImportSessionOutcome.FAILED_NOT_SENT, task.get(5, TimeUnit.SECONDS))
            assertTrue(ctrl.runtime.pendingKeys().isEmpty())
            release.countDown()
            ctrl.runtime.drain()
            main.idleFor(Duration.ofMinutes(1))
            assertFalse(pipe.toString().contains("session"))
        } finally {
            release.countDown()
            ctrl.runtime.stopCore()
        }
    }

    @Test
    fun `cancelling a claimed import while flush is blocked is unknown and never retries`() {
        val ctrl = controller()
        val token = ImportCancelToken()
        val flushing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pipe =
            object : ByteArrayOutputStream() {
                override fun flush() {
                    flushing.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
            }
        ctrl.runtime.install(pipe)
        try {
            val task = FutureTask { ctrl.createImportedSessionDetailed(JSONObject(), cancelToken = token) }
            Thread(task).start()
            assertTrue(flushing.await(5, TimeUnit.SECONDS))
            token.cancel()
            assertEquals(ImportSessionOutcome.OUTCOME_UNKNOWN, task.get(5, TimeUnit.SECONDS))
            assertTrue(ctrl.runtime.pendingKeys().isEmpty())
            release.countDown()
            main.idleFor(Duration.ofMinutes(1))
            ctrl.runtime.drain()
            val onlyFrame =
                pipe
                    .toString()
                    .lineSequence()
                    .filter(String::isNotBlank)
                    .single()
            assertEquals("session/create", JSONObject(onlyFrame).getString("method"))
        } finally {
            release.countDown()
            token.cancel()
            ctrl.runtime.stopCore()
        }
    }

    @Test
    fun `interrupt after claim is unknown and late success cannot update sessions`() {
        val ctrl = controller()
        val written = CountDownLatch(1)
        val pipe =
            object : ByteArrayOutputStream() {
                override fun flush() = written.countDown()
            }
        ctrl.runtime.install(pipe)
        val task =
            FutureTask {
                ctrl.createImportedSessionDetailed(JSONObject(), "/work") to Thread.currentThread().isInterrupted
            }
        val worker = Thread(task)
        try {
            worker.start()
            assertTrue(written.await(5, TimeUnit.SECONDS))
            worker.interrupt()
            assertEquals(ImportSessionOutcome.OUTCOME_UNKNOWN to true, task.get(5, TimeUnit.SECONDS))
            assertTrue(ctrl.runtime.pendingKeys().isEmpty())
            val late = JSONObject().put("session", JSONObject().put("sessionId", "late"))
            ctrl.runtime.receive(JSONObject().put("id", 1).put("result", late))
            main.idleFor(Duration.ofMinutes(1))
            assertTrue(ctrl.sessions.isEmpty())
        } finally {
            worker.interrupt()
            ctrl.runtime.stopCore()
        }
    }

    private class Child : Process() {
        val probed = CountDownLatch(1)
        private val exit = CountDownLatch(1)
        private val output = PipedInputStream()
        private val server = PipedOutputStream(output)
        private val sent = LinkedBlockingQueue<JSONObject>()
        private val input =
            object : ByteArrayOutputStream() {
                override fun flush() {
                    if (size() > 0) sent.add(JSONObject(toString()))
                    probed.countDown()
                    reset()
                }
            }

        override fun getOutputStream() = input

        override fun getInputStream() = output

        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())

        override fun isAlive() = exit.count > 0

        override fun exitValue() = if (isAlive) throw IllegalThreadStateException() else 7

        override fun waitFor(): Int {
            exit.await()
            return exitValue()
        }

        override fun waitFor(
            timeout: Long,
            unit: TimeUnit,
        ) = exit.await(timeout, unit)

        override fun destroy() {
            exit.countDown()
            server.close()
        }

        fun noFrames() = sent.isEmpty()

        fun frame(): JSONObject = checkNotNull(sent.poll(5, TimeUnit.SECONDS))

        fun respond(ok: Boolean = true) {
            val probe = frame()
            assertEquals("session/list", probe.getString("method"))
            val data = JSONObject().put("sessions", JSONArray())
            val reply = JSONObject().put("id", probe.get("id")).put(if (ok) "result" else "error", data)
            server.write("$reply\n".toByteArray())
            server.flush()
        }
    }

    private fun awaitCallbacks(
        results: List<*>,
        count: Int,
    ) {
        until {
            main.idle()
            results.size >= count
        }
        main.idle()
        assertEquals(count, results.size)
    }

    @Test
    fun `spawn does not publish ready and concurrent observers share one health response`() {
        val child = Child()
        val launched = AtomicInteger()
        val runtime =
            CoreRuntime(ctx, {
                launched.incrementAndGet()
                child
            })
        val results = mutableListOf<Boolean>()
        try {
            runtime.start { ok, _ -> results += ok }
            assertTrue(child.probed.await(5, TimeUnit.SECONDS))
            assertFalse(runtime.isRunning)
            assertTrue(runtime.isStarting)
            runtime.start { ok, _ -> results += ok }
            main.idle()
            assertTrue(results.isEmpty())
            assertEquals(RpcSubmission.NOT_SENT, runtime.tryCall("session/create", JSONObject(), null, null))
            child.respond()
            awaitCallbacks(results, 2)
            assertEquals(listOf(true, true), results)
            assertTrue(runtime.isRunning)
            assertEquals(1, launched.get())
        } finally {
            runtime.stopCore()
        }
    }

    @Test
    fun `exit error and silence fail start once and never advertise running`() {
        for (action in listOf("exit", "error", "silence")) {
            val child = Child()
            val runtime = CoreRuntime(ctx, { child }, healthTimeoutMs = if (action == "silence") 50 else 5_000)
            val results = mutableListOf<Boolean>()
            try {
                runtime.start { ok, _ -> results += ok }
                when (action) {
                    "exit" -> child.destroy()
                    "error" -> child.respond(false)
                }
                awaitCallbacks(results, 1)
                assertEquals(listOf(false), results)
                assertTrue(child.waitFor(5, TimeUnit.SECONDS))
                assertFalse(runtime.isRunning)
                assertFalse(runtime.isStarting)
                main.idleFor(Duration.ofMinutes(2))
                assertEquals(listOf(false), results)
            } finally {
                runtime.stopCore()
            }
        }
    }

    @Test
    fun `restart during assembly waits for old gate holder and starts the new generation once`() {
        val first = Child()
        val next = Child()
        val assembly = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val launched = AtomicInteger()
        val runtime =
            CoreRuntime(ctx, {
                check(BackupTransaction.gate.isHeldByCurrentThread)
                if (launched.incrementAndGet() == 1) {
                    assembly.countDown()
                    check(resume.await(10, TimeUnit.SECONDS))
                    first
                } else {
                    next
                }
            })
        val oldResults = mutableListOf<Boolean>()
        val newResults = mutableListOf<Boolean>()
        try {
            runtime.start { ok, _ -> oldResults += ok }
            assertTrue(assembly.await(5, TimeUnit.SECONDS))
            runtime.stopCore()
            repeat(2) { runtime.start { ok, _ -> newResults += ok } }
            assertEquals(1, launched.get())
            resume.countDown()
            next.respond()
            awaitCallbacks(newResults, 2)
            assertEquals(listOf(false), oldResults)
            assertEquals(listOf(true, true), newResults)
            assertFalse(first.isAlive)
            assertEquals(2, launched.get())
        } finally {
            resume.countDown()
            runtime.stopCore()
        }
    }

    @Test
    fun `already dequeued reply and notification cannot cross stop`() {
        val runtime = CoreRuntime(ctx)
        val pipe = ByteArrayOutputStream()
        runtime.install(pipe)
        val results = mutableListOf<String>()
        runtime.events =
            object : CoreRuntime.Events {
                override fun onNotification(
                    method: String,
                    params: JSONObject,
                ) {
                    results += method
                }
            }
        runtime.call("session/send", JSONObject()) { ok, body -> results += if (ok) "success" else body.getString("rpcSubmission") }
        runtime.drain()
        runtime.receive(JSONObject().put("id", 1).put("result", JSONObject()))
        runtime.receive(JSONObject().put("method", "turn.started"))
        runtime.stopCore()
        runtime.install(ByteArrayOutputStream())
        main.idleFor(Duration.ofMinutes(5))
        assertEquals(listOf("ATTEMPTED"), results)
        runtime.stopCore()
    }

    @Test
    fun `answered and pending reverse ids are isolated across three generations`() {
        val children = List(3) { Child() }
        val launches = AtomicInteger()
        val runtime = CoreRuntime(ctx, { children[launches.getAndIncrement()] })
        val handles = mutableListOf<Any>()
        runtime.events =
            object : CoreRuntime.Events {
                override fun onInteractiveReverse(
                    requestId: Any,
                    method: String,
                    params: JSONObject,
                ): Boolean {
                    handles += requestId
                    return true
                }
            }
        val request = JSONObject().put("method", "interaction/requestPermission").put("id", "server-1")
        for (generation in 1..3) {
            val child = children[generation - 1]
            val ready = mutableListOf<Boolean>()
            try {
                runtime.start { ok, _ -> ready += ok }
                child.respond()
                awaitCallbacks(ready, 1)
                assertEquals(listOf(true), ready)
                runtime.receive(request)
                runtime.receive(request)
                assertEquals(generation, handles.size)
                assertTrue(runtime.isReversePending(handles.last()))
                if (generation == 2) continue
                for (handle in handles) runtime.respond(handle, JSONObject().put("index", handles.indexOf(handle) + 1))
                runtime.respondError(handles.last(), -1, "duplicate")
                runtime.drain()
                val frame = child.frame()
                assertEquals("server-1", frame.getString("id"))
                assertEquals(generation, frame.getJSONObject("result").getInt("index"))
                assertTrue(child.noFrames())
            } finally {
                runtime.stopCore()
            }
        }
    }

    @Test
    fun `background session read cannot publish a snapshot after stop`() {
        val ctrl = controller()
        val parsing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val messages =
            object : JSONArray() {
                override fun optJSONObject(index: Int): JSONObject? {
                    parsing.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    return super.optJSONObject(index)
                }
            }
        messages.put(JSONObject().put("info", JSONObject().put("id", "stale")))
        val body = JSONObject().put("session", JSONObject().put("sessionId", "old")).put("messages", messages)
        val results = mutableListOf<Boolean>()
        ctrl.runtime.install(ByteArrayOutputStream())
        try {
            ctrl.openSession("old") { results += it }
            ctrl.runtime.drain()
            ctrl.runtime.receive(JSONObject().put("id", 1).put("result", body))
            main.idle()
            assertTrue(parsing.await(5, TimeUnit.SECONDS))
            ctrl.runtime.stopCore()
            ctrl.runtime.install(ByteArrayOutputStream())
            release.countDown()
            awaitCallbacks(results, 1)
            assertEquals(listOf(false), results)
            assertTrue(ctrl.messages.isEmpty())
            assertEquals(null, ctrl.currentSessionId)
        } finally {
            release.countDown()
            ctrl.runtime.stopCore()
        }
    }

    @Test
    fun `restart while waiting on backup gate skips cancelled factory`() {
        val launched = AtomicInteger()
        val child = Child()
        val runtime =
            CoreRuntime(ctx, {
                launched.incrementAndGet()
                child
            })
        val old = mutableListOf<Boolean>()
        val fresh = mutableListOf<Boolean>()
        try {
            BackupTransaction.gate.lock()
            try {
                runtime.start { ok, _ -> old += ok }
                until { BackupTransaction.gate.hasQueuedThreads() }
                runtime.stopCore()
                runtime.start { ok, _ -> fresh += ok }
                until { BackupTransaction.gate.queueLength >= 2 }
            } finally {
                BackupTransaction.gate.unlock()
            }
            child.respond()
            awaitCallbacks(fresh, 1)
            assertEquals(listOf(false), old)
            assertEquals(listOf(true), fresh)
            assertEquals(1, launched.get())
        } finally {
            runtime.stopCore()
        }
    }
}
