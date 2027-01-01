package com.coda.mobileui.core

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.coda.mobileui.workspace.WorkspaceActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.util.concurrent.PausedExecutorService
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WorkspaceLinuxGateTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val linux by lazy { LinuxEnv(ctx) }
    private val timeout = 30L
    private val executor = Executors.newSingleThreadExecutor { Thread(it).apply { isDaemon = true } }

    @After
    fun clean() {
        executor.shutdownNow()
        BackupTransaction::class.java
            .getDeclaredField("relaunchPending")
            .apply { isAccessible = true }
            .setBoolean(null, false)
    }

    private fun extract() {
        File(linux.rootfs, "bin/sh").apply {
            parentFile!!.mkdirs()
            writeText("shell")
        }
    }

    @Test
    fun `workspace waits behind import then recovers the old root before deciding whether to extract`() {
        val sentinel = File(linux.rootfs, "user")
        val started = CountDownLatch(1)
        val extracted = CountDownLatch(1)
        val ready =
            BackupTransaction.withActiveProcess {
                extract()
                sentinel.writeText("keep")
                File(linux.home, LinuxEnv.MARKER).writeText(checkNotNull(linux.assetVersion()))
                assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.ROOTFS)) is BackupRollback.Outcome.Created)
                linux.home.deleteRecursively()
                val result =
                    executor.submit<Boolean> {
                        started.countDown()
                        linux.ensureWorkspaceReady({}, {
                            extracted.countDown()
                            linux.rootfs.deleteRecursively()
                            extract()
                        }) { true }
                    }
                assertTrue(started.await(timeout, TimeUnit.SECONDS))
                // 不靠休眠推断是否阻塞：等待实际排到恢复门前，或错误地开始装配。
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeout)
                while (!BackupTransaction.gate.hasQueuedThreads() && !result.isDone && System.nanoTime() < deadline) Thread.yield()
                assertTrue(BackupTransaction.gate.hasQueuedThreads())
                assertFalse(linux.home.exists())
                result
            }
        assertTrue(ready.get(timeout, TimeUnit.SECONDS))
        assertEquals(1L, extracted.count)
        assertEquals("keep", sentinel.readText())
        assertFalse(BackupRollback.isPendingRetryable(ctx))
    }

    @Test
    fun `failed recovery blocks install and a later workspace retry must recover first`() {
        val file = File(ctx.filesDir, "before").apply { writeText("original") }
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.USER_FILES)) is BackupRollback.Outcome.Created)
        // 用同名目录让第一次恢复确定失败，移除障碍后再试；不能在失败时触碰 linux/。
        assertTrue(file.delete() && file.mkdir())
        assertFalse(linux.ensureWorkspaceReady({}, ::extract) { true })
        assertFalse(linux.home.exists())
        assertTrue(BackupRollback.isPendingRetryable(ctx))
        assertTrue(file.delete())
        assertTrue(linux.ensureWorkspaceReady({}, ::extract) { file.readText() == "original" })
        assertFalse(BackupRollback.isPendingRetryable(ctx))
    }

    @Test
    fun `workspace owns the gate until extraction and probing finish and core child does not reacquire it`() {
        val extracting = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val ready =
            executor.submit<Boolean> {
                linux.ensureWorkspaceReady({}, {
                    extracting.countDown()
                    check(finish.await(timeout, TimeUnit.SECONDS))
                    extract()
                }) { BackupTransaction.gate.isHeldByCurrentThread }
            }
        try {
            assertTrue(extracting.await(timeout, TimeUnit.SECONDS))
            assertFalse(BackupTransaction.tryRun { error("backup during install") })
        } finally {
            finish.countDown()
        }
        assertTrue(ready.get(timeout, TimeUnit.SECONDS))
        assertTrue(BackupTransaction.tryRun { })
        // 模拟已持门的核心父线程等待装配子线程，子线程走原入口，不能再取恢复门。
        BackupTransaction.withActiveProcess {
            assertTrue(executor.submit<Boolean> { linux.ensureReady() }.get(timeout, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `workspace retries probes without extracting and core repairs bootstrap inside the parent gate`() {
        assertFalse(linux.ensureWorkspaceReady({}, ::extract) { false })
        val user = File(linux.rootfs, "user").apply { writeText("keep") }
        assertTrue(linux.ensureWorkspaceReady({}, { error("already extracted") }) { BackupTransaction.gate.isHeldByCurrentThread })
        val loader = File(linux.home, "bin/loader")
        val expected = loader.inputStream().use { it.payloadFingerprint() }
        assertTrue(loader.delete())
        val ready =
            executor.submit<Pair<Boolean, Boolean>> {
                BackupTransaction.withActiveProcess {
                    prepareRuntimeFiles({ true }) { LinuxEnv(ctx).ensureReady() }
                }
            }
        assertEquals(true to true, ready.get(timeout, TimeUnit.SECONDS))
        assertEquals(expected, loader.inputStream().use { it.payloadFingerprint() })
        assertTrue(File(linux.home, ".bootstrap").isFile)
        assertEquals("keep", user.readText())
    }

    @Test
    fun `queued terminal launch has to reacquire the active gate when the worker actually runs`() {
        val host = Robolectric.buildActivity(WorkspaceActivity::class.java).get()
        val io = PausedExecutorService()
        ReflectionHelpers.setField(host, "worker", io)
        ReflectionHelpers.setField(host, "envState", 2)
        var began = false
        var rejected = false
        host.ensureEnv { ready ->
            assertTrue(ready)
            host.background({ began = true }, {}, onError = { rejected = true })
        }
        assertTrue(BackupTransaction.tryRun { BackupTransaction.markRelaunchPending() })
        assertTrue(io.runNext())
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(began)
        assertTrue(rejected)
        io.shutdownNow()
    }

    @Test
    fun `cached and pending ready callbacks cannot admit workspace writers during backup or relaunch`() {
        assertTrue(linux.install({}, ::extract) { true })
        val host = Robolectric.buildActivity(WorkspaceActivity::class.java).get()
        val io = PausedExecutorService()
        ReflectionHelpers.setField(host, "worker", io)
        ReflectionHelpers.setField(host, "env", linux)
        val results = mutableListOf<Boolean>()
        host.ensureEnv { results += it }
        assertTrue(io.runNext())
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val backup =
            executor.submit<Boolean> {
                BackupTransaction.tryRun {
                    holding.countDown()
                    check(release.await(timeout, TimeUnit.SECONDS))
                    BackupTransaction.markRelaunchPending()
                }
            }
        try {
            assertTrue(holding.await(timeout, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(true in results)
            ReflectionHelpers.setField(host, "envState", 2)
            host.ensureEnv { results += it }
            assertFalse(true in results)
        } finally {
            release.countDown()
        }
        assertTrue(backup.get(timeout, TimeUnit.SECONDS))
        while (io.runNext()) shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(false, false), results)
        io.shutdownNow()
    }
}
