package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class GatewayShutdownTest {
    private class Child : Process() {
        val forced = CountDownLatch(1)
        val waitingAfterForce = CountDownLatch(1)
        val exited = CountDownLatch(1)
        var stubborn = false
        var throwOnDestroy = false
        var falseExit = false

        override fun getOutputStream() = error("unused")

        override fun getInputStream() = error("unused")

        override fun getErrorStream() = error("unused")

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

    private fun eachGateway(test: (Child, () -> Boolean) -> Unit) {
        for (gateway in listOf(ProxyHost, WorkBuddyGateway)) {
            val child = Child()
            val process = gateway.javaClass.getDeclaredField("process").apply { isAccessible = true }
            process.set(null, child)
            val stop = { if (gateway === ProxyHost) ProxyHost.stop() else WorkBuddyGateway.stop() }
            try {
                test(child, stop)
            } finally {
                child.exited.countDown()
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
