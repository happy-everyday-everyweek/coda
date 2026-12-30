package com.coda.mobileui.core

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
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
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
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
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(BackupTransaction.tryRun { error("导入不能插进回滚和网关启动之间") })
        } finally {
            release.countDown()
        }
        assertEquals(OAuthLogin.GatewayStatus(false, false), startup.get(10, TimeUnit.SECONDS))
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
            val backup =
                workers.submit {
                    assertThrows(IllegalStateException::class.java) {
                        BackupTransaction.tryRun { runtime.stopForBackup(100) }
                    }
                }
            backup.get(3, TimeUnit.SECONDS)
            assertTrue(destroyed.await(1, TimeUnit.SECONDS))
            assertTrue(forced.await(1, TimeUnit.SECONDS))
            assertFalse(writer.isDone)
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
            writer.get(5, TimeUnit.SECONDS)
            val pending =
                CoreRuntime::class.java
                    .getDeclaredField("pending")
                    .apply { isAccessible = true }
                    .get(runtime) as PendingRpc
            assertEquals(1, pending.keys.size)
        } finally {
            exited.countDown()
            release.countDown()
        }
    }
}
