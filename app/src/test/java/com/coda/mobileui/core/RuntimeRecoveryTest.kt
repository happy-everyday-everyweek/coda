package com.coda.mobileui.core

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.coda.mobileui.CodaApp
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RuntimeRecoveryTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val workers = Executors.newFixedThreadPool(2)

    @After
    fun cleanup() {
        workers.shutdownNow()
        assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS))
        BackupRollback.discard(ctx)
        ProviderStore.invalidateReadCache()
    }

    @Test
    fun `cold gateway startup recovers interrupted providers and excludes a competing import`() {
        assertTrue(ProviderStore.save(ctx, emptyList()))
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.PROVIDERS)) is BackupRollback.Outcome.Created)
        val temporary =
            ProviderStore.Provider(
                "workbuddy",
                "temporary",
                "openai-chat-completions",
                "http://localhost/v1",
                "k",
                mutableListOf("m"),
                origin = ProviderStore.ProviderOrigin.OAUTH,
            )
        assertTrue(ProviderStore.save(ctx, listOf(temporary)))
        assertTrue(ProviderStore.load(ctx).any { it.isOAuthManaged })
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val watched =
            object : ContextWrapper(ctx) {
                override fun getFilesDir(): File {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    check(BackupTransaction.gate.isHeldByCurrentThread)
                    return super.getFilesDir()
                }
            }
        val startup = workers.submit<OAuthLogin.GatewayStatus?> { OAuthLogin.reconcileStoredGateways(watched) }
        lateinit var concurrent: Future<OAuthLogin.GatewayStatus?>
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            concurrent = workers.submit<OAuthLogin.GatewayStatus?> { OAuthLogin.reconcileStoredGateways(ctx) }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!concurrent.isDone && !BackupTransaction.gate.hasQueuedThreads() && System.nanoTime() < deadline) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1))
            }
            assertTrue(BackupTransaction.gate.hasQueuedThreads())
            assertFalse(concurrent.isDone)
            assertFalse(BackupTransaction.tryRun { error("导入不能插进回滚和网关启动之间") })
        } finally {
            release.countDown()
        }
        assertEquals(OAuthLogin.GatewayStatus(false, false), startup.get(10, TimeUnit.SECONDS))
        assertEquals(OAuthLogin.GatewayStatus(false, false), concurrent.get(10, TimeUnit.SECONDS))
        assertFalse(BackupRollback.isPendingRetryable(ctx))
        assertTrue(ProviderStore.load(ctx).none { it.isOAuthManaged })
    }

    @Test
    fun `activity recreation cannot read providers or restart gateways during backup`() {
        val read = CountDownLatch(1)
        val watched =
            object : ContextWrapper(ctx) {
                override fun getFilesDir(): File {
                    read.countDown()
                    check(BackupTransaction.gate.isHeldByCurrentThread)
                    return super.getFilesDir()
                }
            }
        lateinit var startup: Future<OAuthLogin.GatewayStatus?>
        assertTrue(
            BackupTransaction.tryRun {
                startup = workers.submit<OAuthLogin.GatewayStatus?> { OAuthLogin.reconcileStoredGateways(watched) }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!startup.isDone && !BackupTransaction.gate.hasQueuedThreads() && System.nanoTime() < deadline) {
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1))
                }
                assertTrue(BackupTransaction.gate.hasQueuedThreads())
                assertEquals(1L, read.count)
            },
        )
        assertNotNull(startup.get(5, TimeUnit.SECONDS))
        assertEquals(0L, read.count)
    }

    @Test
    fun `failed recovery skips automatic reconciliation and interactive gateway startup`() {
        val target = ProviderStore.metaFileFor(ctx).apply { writeText("""{"providers":{"before":{}}}""") }
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.PROVIDERS)) is BackupRollback.Outcome.Created)
        assertTrue(target.delete() && target.mkdir())
        assertNull(OAuthLogin.reconcileStoredGateways(ctx))
        assertFalse(OAuthLogin.prepare(ctx, OAuthProviders.all.first()) { error("不应开始装配网关") })
        assertTrue(BackupRollback.isPendingRetryable(ctx))
    }

    @Test
    @Config(application = CodaApp::class)
    fun `application startup restores a true phone switch even when the interrupted import disabled it`() {
        val app = ApplicationProvider.getApplicationContext<CodaApp>()
        val phone = app.getSharedPreferences(PhoneControl.PREFS, Context.MODE_PRIVATE)
        // 让 onCreate 排队的后台启动不能在构造中断现场时提前消费回滚点。
        BackupTransaction.withActiveProcess {
            PhoneControl.stopServer()
            try {
                // 启用状态必须有同一份 token 和 CLI 配置；只恢复裸开关不应启动服务。
                assertTrue(PhoneControl.syncMcpConfig(app, enable = true))
                val originalToken = PhoneControl.token(app)
                assertTrue(phone.edit().putBoolean("enabled", true).commit())
                assertTrue(BackupRollback.create(app, setOf(BackupCategory.PREFS)) is BackupRollback.Outcome.Created)
                assertTrue(
                    phone
                        .edit()
                        .putBoolean("enabled", false)
                        .remove("token")
                        .commit(),
                )
                assertTrue(PhoneControl.syncMcpConfig(app, enable = false))
                assertFalse(PhoneControl.isEnabled(app))
                assertFalse(PhoneControl.isServerRunning())
                app.startPhoneControl()
                assertTrue(PhoneControl.isEnabled(app))
                assertEquals(originalToken, PhoneControl.token(app))
                assertTrue(PhoneControl.isServerRunning())
                assertFalse(BackupRollback.isPendingRetryable(app))
            } finally {
                PhoneControl.stopServer()
                phone.edit().clear().commit()
            }
        }
    }

    @Test
    fun `retryable rollback failure stops both installers before any assets are opened`() {
        val target = ProviderStore.metaFileFor(ctx).apply { writeText("""{"providers":{"before":{}}}""") }
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.PROVIDERS)) is BackupRollback.Outcome.Created)
        assertTrue(target.delete() && target.mkdir())
        val runtime = CoreRuntime(ctx)
        var result: Boolean? = null
        try {
            runtime.start { ok, _ -> result = ok }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (result == null && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(2)
            }
            assertEquals(false, result)
            assertTrue(BackupRollback.isPendingRetryable(ctx))
            assertFalse(File(ctx.filesDir, "linux").exists())
            assertTrue(File(ctx.filesDir, "core").listFiles().orEmpty().isEmpty())
        } finally {
            runtime.stopCore()
        }
    }

    @Test
    fun `only a successful response to a pending request clears verification on retry`() {
        val runtime = CoreRuntime(ctx)
        val retry = CoreRuntime::class.java.getDeclaredField("verifyOnRetry").apply { isAccessible = true }
        retry.setBoolean(runtime, true)
        CoreRuntime::class.java.getDeclaredField("writer").apply {
            isAccessible = true
            set(runtime, OutputStreamWriter(ByteArrayOutputStream()))
        }
        val handle = CoreRuntime::class.java.getDeclaredMethod("handleFrame", JSONObject::class.java).apply { isAccessible = true }
        try {
            runtime.call("session/list", JSONObject()) { _, _ -> }
            handle.invoke(runtime, JSONObject().put("id", 42).put("result", JSONObject()))
            assertTrue(retry.getBoolean(runtime))
            handle.invoke(runtime, JSONObject().put("id", 1).put("error", JSONObject()))
            assertTrue(retry.getBoolean(runtime))
            runtime.call("session/list", JSONObject()) { _, _ -> }
            handle.invoke(runtime, JSONObject().put("id", 2).put("result", JSONObject()))
            assertFalse(retry.getBoolean(runtime))
        } finally {
            runtime.stopCore()
        }
    }

    @Test
    fun `queue is bounded, timed out actions are skipped, stop and late replies never double complete`() {
        val runtime = CoreRuntime(ctx)
        val flushing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val drained = CountDownLatch(1)
        val pipe =
            object : ByteArrayOutputStream() {
                override fun flush() {
                    if (flushing.count > 0) {
                        flushing.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    } else {
                        drained.countDown()
                    }
                }
            }
        CoreRuntime::class.java.getDeclaredField("writer").apply {
            isAccessible = true
            set(runtime, OutputStreamWriter(pipe))
        }
        val results = mutableListOf<Boolean>()
        val main = shadowOf(Looper.getMainLooper())
        try {
            runtime.call("blocked", JSONObject()) { ok, _ -> results += ok }
            assertTrue(flushing.await(2, TimeUnit.SECONDS))
            runtime.call("session/send", JSONObject(), 50) { ok, _ -> results += ok }
            main.idleFor(Duration.ofMillis(51))
            val late = JSONObject().put("id", 2).put("result", JSONObject())
            CoreRuntime::class.java.getDeclaredMethod("handleFrame", JSONObject::class.java).run {
                isAccessible = true
                invoke(runtime, late)
            }
            main.idle()
            assertEquals(listOf(false), results)
            val rejected =
                (0..1024).firstOrNull {
                    runtime.tryCall("queued", JSONObject(), null, null) == RpcSubmission.NOT_SENT
                }
            assertNotNull(rejected)
            assertEquals(
                RpcSubmission.NOT_SENT,
                runtime.tryCall("session/create", JSONObject(), 100) { _, _ -> error("未受理请求不能回调") },
            )
            release.countDown()
            assertTrue(drained.await(2, TimeUnit.SECONDS))
            val queue =
                CoreRuntime::class.java.getDeclaredField("writeQueue").run {
                    isAccessible = true
                    get(runtime) as ThreadPoolExecutor
                }
            queue.submit {}.get(5, TimeUnit.SECONDS)
            val frames =
                pipe
                    .toString()
                    .lineSequence()
                    .filter { it.isNotBlank() }
                    .map { JSONObject(it) }
                    .toList()
            assertEquals("blocked", frames.first().getString("method"))
            assertTrue(frames.drop(1).all { it.getString("method") == "queued" })
            assertEquals(frames.map { it.getInt("id") }.sorted(), frames.map { it.getInt("id") })
            main.idleFor(Duration.ofMinutes(5))
            assertEquals(listOf(false, false), results)
            runtime.call("also pending", JSONObject()) { ok, _ -> results += ok }
            runtime.stopCore()
            main.idleFor(Duration.ofMinutes(5))
            assertEquals(listOf(false, false, false), results)
        } finally {
            release.countDown()
            runtime.stopCore()
        }
    }

    @Test
    fun `blocked RPC flush cannot postpone the backup deadline or hold the gate`() =
        assertBoundedStop { runtime -> runtime.tryCall("test", JSONObject(), null, null) }

    @Test
    fun `already running start callback can block in RPC without blocking the backup watchdog`() =
        assertBoundedStop { runtime ->
            runtime.start { ok, _ ->
                assertTrue(ok)
                runtime.tryCall("session/list", JSONObject(), null, null)
            }
        }

    private fun assertBoundedStop(submit: (CoreRuntime) -> Unit) {
        val runtime = CoreRuntime(ctx)
        val flushing = CountDownLatch(1)
        val destroyed = CountDownLatch(1)
        val forced = CountDownLatch(1)
        val exited = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pipe =
            object : OutputStream() {
                override fun write(b: Int) = Unit

                override fun flush() {
                    flushing.countDown()
                    release.await()
                    error("旧管道已关闭")
                }
            }
        val child =
            object : Process() {
                override fun getOutputStream() = pipe

                override fun getInputStream() = ByteArrayInputStream(byteArrayOf())

                override fun getErrorStream() = inputStream

                override fun destroy() = destroyed.countDown()

                override fun destroyForcibly(): Process = apply { forced.countDown() }

                override fun isAlive() = exited.count > 0

                override fun exitValue(): Int = if (isAlive) throw IllegalThreadStateException() else 0

                override fun waitFor(): Int {
                    exited.await()
                    return 0
                }

                override fun waitFor(
                    timeout: Long,
                    unit: TimeUnit,
                ) = exited.await(unit.toMillis(timeout).coerceAtMost(100), TimeUnit.MILLISECONDS) // 加速看门狗超时
            }
        CoreRuntime::class.java
            .getDeclaredField("process")
            .apply { isAccessible = true }
            .set(runtime, child)
        val writerField = CoreRuntime::class.java.getDeclaredField("writer").apply { isAccessible = true }
        writerField.set(runtime, OutputStreamWriter(pipe))
        try {
            val writer = workers.submit { submit(runtime) }
            assertTrue(flushing.await(5, TimeUnit.SECONDS))
            val oldQueue =
                CoreRuntime::class.java.getDeclaredField("writeQueue").run {
                    isAccessible = true
                    get(runtime) as ThreadPoolExecutor
                }
            val backup =
                workers.submit {
                    assertThrows(IllegalStateException::class.java) {
                        BackupTransaction.tryRun { runtime.stopForBackup(100) }
                    }
                }
            backup.get(3, TimeUnit.SECONDS)
            assertTrue(destroyed.await(1, TimeUnit.SECONDS))
            assertTrue(forced.await(1, TimeUnit.SECONDS))
            writer.get(1, TimeUnit.SECONDS) // 调用方已返回；堵住的只是这一代的写线程。
            assertTrue(BackupTransaction.tryRun {})
            assertThrows(IllegalStateException::class.java) {
                BackupTransaction.withActiveProcess { runtime.stopForBackup(0) }
            }
            // 进程已退出，但旧 flush 的异常晚于下一代请求到达。
            exited.countDown()
            BackupTransaction.withActiveProcess { runtime.stopForBackup() }
            writerField.set(runtime, OutputStreamWriter(ByteArrayOutputStream()))
            runtime.tryCall("new", JSONObject(), null) { _, _ -> }
            release.countDown()
            assertTrue(oldQueue.awaitTermination(5, TimeUnit.SECONDS))
            val pending =
                CoreRuntime::class.java
                    .getDeclaredField("pending")
                    .apply { isAccessible = true }
                    .get(runtime) as PendingRpc
            assertEquals(1, pending.keys.size)
        } finally {
            exited.countDown()
            release.countDown()
            runtime.stopCore()
        }
    }
}
