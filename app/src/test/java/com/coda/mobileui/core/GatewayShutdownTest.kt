package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class GatewayShutdownTest {
    @get:Rule
    val temp = TemporaryFolder()

    private class Child : Process() {
        val forced = CountDownLatch(1)
        val waitingAfterForce = CountDownLatch(1)
        val exited = CountDownLatch(1)
        var stubborn = false
        var throwOnDestroy = false
        var falseExit = false

        val stderr = PipedOutputStream()
        private val errors = PipedInputStream(stderr)

        override fun getOutputStream() = error("unused")

        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())

        override fun getErrorStream() = errors

        override fun destroy() = check(!throwOnDestroy)

        override fun destroyForcibly(): Process = apply { forced.countDown() }

        override fun isAlive() = exited.count != 0L

        override fun exitValue(): Int = if (isAlive) throw IllegalThreadStateException() else 0

        override fun waitFor(): Int {
            exited.await()
            return 0
        }

        override fun waitFor(
            timeout: Long,
            unit: TimeUnit,
        ): Boolean {
            if (falseExit) return true
            if (forced.count != 0L || stubborn) return false
            waitingAfterForce.countDown()
            return exited.await(timeout, unit)
        }
    }

    private fun eachGateway(
        log: File? = null,
        test: (Child, () -> Boolean) -> Unit,
    ) {
        for (gateway in listOf(ProxyHost, WorkBuddyGateway)) {
            val child = Child()
            val process = gateway.javaClass.getDeclaredField("process").apply { isAccessible = true }
            process.set(null, child)
            val stop = { if (gateway === ProxyHost) ProxyHost.stop() else WorkBuddyGateway.stop() }
            try {
                if (log != null) {
                    log.writeText("")
                    val pump = gateway.javaClass.getDeclaredMethod("pump", Process::class.java, File::class.java)
                    pump.isAccessible = true
                    BackupTransaction.withActiveProcess { pump.invoke(gateway, child, log) }
                }
                test(child, stop)
            } finally {
                child.exited.countDown()
                child.stderr.close()
                BackupTransaction.withActiveProcess { stop() }
                process.set(null, null)
            }
        }
    }

    @Test
    fun `backup waits for actual exit after asynchronous force kill`() =
        eachGateway { child, stop ->
            val worker = Executors.newSingleThreadExecutor()
            try {
                val backup = worker.submit<Boolean> { BackupTransaction.withActiveProcess { stop() } }
                assertTrue(child.waitingAfterForce.await(5, TimeUnit.SECONDS))
                assertFalse(backup.isDone)
                child.exited.countDown()
                assertTrue(backup.get(5, TimeUnit.SECONDS))
            } finally {
                child.exited.countDown()
                worker.shutdownNow()
            }
        }

    @Test
    fun `backup waits for the final log line even after child exit`() {
        val log = temp.newFile()
        eachGateway(log) { child, stop ->
            val worker = Executors.newSingleThreadExecutor()
            try {
                val backup = worker.submit<Boolean> { BackupTransaction.withActiveProcess { stop() } }
                assertTrue(child.waitingAfterForce.await(5, TimeUnit.SECONDS))
                child.exited.countDown()
                assertThrows(TimeoutException::class.java) { backup.get(200, TimeUnit.MILLISECONDS) }
                child.stderr.writer().use { it.write("last line") }
                assertTrue(backup.get(5, TimeUnit.SECONDS))
                assertEquals(listOf("last line"), log.readLines())
            } finally {
                child.exited.countDown()
                child.stderr.close()
                worker.shutdownNow()
            }
        }
    }

    @Test
    fun `log drain timeout blocks both backup and restart until retry succeeds`() {
        val shutdown = GatewayShutdown(graceMs = 100)
        val child = Child().apply { exited.countDown() }
        val release = CountDownLatch(1)
        BackupTransaction.withActiveProcess {
            shutdown.startLogPump("held-log") { release.await() }
            try {
                assertFalse(shutdown.terminate(child))
                assertFalse(shutdown.retryPending())
            } finally {
                release.countDown()
            }
            assertTrue(shutdown.retryPending())
        }
    }

    @Test
    fun `stubborn children block backup and stay tracked on retry`() =
        eachGateway { child, stop ->
            child.stubborn = true
            BackupTransaction.withActiveProcess {
                assertFalse(stop())
                assertEquals(0L, child.forced.count)
                assertFalse(stop())
                child.exited.countDown()
                assertTrue(stop())
            }
        }

    @Test
    fun `a successful wait cannot hide a still live process`() =
        eachGateway { child, stop ->
            child.falseExit = true
            BackupTransaction.withActiveProcess { assertFalse(stop()) }
        }

    @Test
    fun `destroy failure cannot be mistaken for a stopped gateway`() =
        eachGateway { child, stop ->
            child.throwOnDestroy = true
            BackupTransaction.withActiveProcess {
                assertFalse(stop())
                assertFalse(stop())
            }
        }
}
