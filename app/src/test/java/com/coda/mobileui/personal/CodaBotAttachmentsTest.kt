package com.coda.mobileui.personal

import android.app.Application
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CodaBotAttachmentsTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val dir get() = File(ctx.filesDir, "coda-bot/attachments").apply { mkdirs() }

    @After
    fun tearDown() {
        CodaBotStore.clearMessages(ctx)
        dir.deleteRecursively()
    }

    @Test
    fun cancelledAndFailedStreamsLeaveNoPartialCopiesOrReservations() {
        for (failure in listOf(CancellationException(), IOException())) {
            val source =
                object : InputStream() {
                    var first = true

                    override fun read(): Int = throw failure

                    override fun read(bytes: ByteArray): Int {
                        if (!first) throw failure
                        first = false
                        return 1
                    }
                }
            assertThrows(failure.javaClass) { CodaBotAttachments.copy(ctx, "doc", -1) { source } }
            assertTrue(dir.listFiles()!!.isEmpty())
        }
        assertThrows(IllegalStateException::class.java) {
            CodaBotAttachments.copy(ctx, "large", 20L * 1024 * 1024 + 1) { throw AssertionError("must not open") }
        }
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test
    fun reservedSpaceCannotBeOverbookedEvenWhenProviderUnderreports() {
        val existing = File(dir, "1700000000000-full")
        RandomAccessFile(existing, "rw").use { it.setLength(100L * 1024 * 1024 - 3) }
        val last =
            CodaBotAttachments.copy(ctx, "last", -1) {
                assertThrows(IllegalStateException::class.java) {
                    CodaBotAttachments.copy(ctx, "second", 1) { "x".byteInputStream() }
                }
                "ok".byteInputStream()
            }
        assertThrows(IllegalStateException::class.java) {
            CodaBotAttachments.copy(ctx, "lies", 1) { "xx".byteInputStream() }
        }
        assertEquals(setOf(existing, last), dir.listFiles()!!.toSet())
        assertEquals(1, CodaBotAttachments.clean(ctx, confirmed = true))
        assertEquals("ok", last.readText())
        CodaBotAttachments.delivered(last)
        assertEquals(1, CodaBotAttachments.clean(ctx, confirmed = true))
    }

    @Test
    fun delayedToolReadSurvivesHistoryClearAndCloseTimeoutUntilLoopActuallyExits() {
        val target = CodaBotAttachments.copy(ctx, "doc", -1) { "payload".byteInputStream() }
        val sent = CodaBotAttachments.References()
        var terminated = false
        val delayed = ArrayDeque<Runnable>()
        val queue =
            CodaBotBridgeQueue<Unit>(
                executor = Executor { it.run() },
                scheduleRecheck = { delayed.addLast(it) },
                closeBridge = {},
                isTerminated = { terminated },
            )
        val generation = queue.Generation(onReleased = sent::clear) { Unit }
        sent.retain(target.absolutePath)
        CodaBotAttachments.delivered(target)
        generation.submit({ throw it }) {}
        CodaBotStore.clearMessages(ctx)
        generation.close {}
        assertEquals(0, CodaBotAttachments.clean(ctx, confirmed = true))
        assertEquals("payload", target.readText())
        terminated = true
        delayed.removeFirst().run()
        assertEquals(1, CodaBotAttachments.clean(ctx, confirmed = true))
        assertFalse(target.exists())
    }

    @Test
    fun partialHistoryPreventsDeletionEvenOnConfirmation() {
        val target = CodaBotAttachments.copy(ctx, "doc", -1) { "payload".byteInputStream() }
        CodaBotAttachments.delivered(target)
        File(dir.parentFile, "messages.jsonl").writeText("{broken")
        assertThrows(IllegalStateException::class.java) { CodaBotAttachments.clean(ctx, confirmed = true) }
        assertEquals("payload", target.readText())
    }

    @Test
    fun countLimitAppliesEvenToEmptyAttachments() {
        repeat(256) { File(dir, "1700000000000-$it").createNewFile() }
        assertThrows(IllegalStateException::class.java) {
            CodaBotAttachments.copy(ctx, "extra", 0) { throw AssertionError("must not open") }
        }
        assertEquals(256, dir.listFiles()!!.size)
    }

    @Test
    fun cleanerCannotFollowLinkedDirectoryIntoOtherStorage() {
        val target = File(ctx.cacheDir, "1700000000000-not-an-attachment").apply { writeText("private") }
        val link = dir
        assertTrue(link.delete())
        Files.createSymbolicLink(link.toPath(), target.parentFile!!.toPath())
        try {
            assertThrows(IllegalStateException::class.java) { CodaBotAttachments.clean(ctx, confirmed = true) }
            assertEquals("private", target.readText())
        } finally {
            Files.delete(link.toPath())
        }
    }
}
