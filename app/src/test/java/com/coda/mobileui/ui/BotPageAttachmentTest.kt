package com.coda.mobileui.ui

import android.app.Application
import android.net.Uri
import androidx.activity.ComponentActivity
import com.coda.mobileui.personal.CodaBotAttachments
import com.coda.mobileui.personal.CodaBotMessage
import com.coda.mobileui.personal.CodaBotStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.io.RandomAccessFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BotPageAttachmentTest {
    private lateinit var host: ComponentActivity
    private lateinit var state: BotPageState
    private lateinit var dir: File
    private lateinit var source: File
    private val jobs = ArrayDeque<() -> Unit>()

    @Before
    fun setUp() {
        host = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        dir = File(host.filesDir, "coda-bot/attachments").apply { mkdirs() }
        source = File(host.cacheDir, "note.txt").apply { writeText("payload") }
        state = BotPageState(host, {}, submitBotIo = jobs::add)
    }

    @After
    fun tearDown() {
        state.close()
        CodaBotStore.clearMessages(host)
        dir.deleteRecursively()
    }

    @Test
    fun fullBudgetRejectsAnotherCopyWithoutEvictingFreshFiles() {
        val existing = File(dir, "1700000000000-existing")
        RandomAccessFile(existing, "rw").use { it.setLength(100L * 1024 * 1024) }
        state.importAttachment(Uri.fromFile(source))
        jobs.removeFirst().invoke()
        assertEquals("", state.input)
        assertEquals(listOf(existing), dir.listFiles()!!.toList())
        assertTrue(ShadowToast.getTextOfLatestToast().contains("空间"))
    }

    private fun attach(): File {
        state.importAttachment(Uri.fromFile(source))
        jobs.removeFirst().invoke()
        return dir.listFiles()!!.single().also { assertTrue(state.input.contains(it.absolutePath)) }
    }

    @Test
    fun cleanupProtectsDraftAndQuoteUntilEditedThenOnlyDeletesCopy() {
        val copy = attach()
        state.clearUnusedAttachments()
        jobs.removeFirst().invoke()
        assertEquals("payload", copy.readText())
        state.quoteReply(CodaBotMessage(fromUser = true, text = state.input))
        state.input = "edited"
        assertEquals(0, CodaBotAttachments.clean(host, confirmed = true))
        state.clearReply()
        assertEquals(0, CodaBotAttachments.clean(host))
        state.clearUnusedAttachments()
        jobs.removeFirst().invoke()
        assertFalse(copy.exists())
        assertEquals("payload", source.readText())
    }

    @Test
    fun closeDiscardsLateImportButDoesNotDeleteDeliveredFiles() {
        val delivered = attach()
        state.importAttachment(Uri.fromFile(source))
        state.close()
        while (jobs.isNotEmpty()) jobs.removeFirst().invoke()
        assertEquals(listOf(delivered), dir.listFiles()!!.toList())
        assertEquals("payload", delivered.readText())
    }

    @Test
    fun sendSurvivesClosePendingWriteAndHistoryUntilCleared() {
        val copy = attach()
        state.sendMessage()
        assertEquals("", state.input)
        state.close()
        assertEquals(0, CodaBotAttachments.clean(host, confirmed = true))
        jobs.removeFirst().invoke()
        assertTrue(
            CodaBotStore
                .messages(host)
                .single()
                .text
                .contains(copy.absolutePath),
        )
        assertEquals(0, CodaBotAttachments.clean(host, confirmed = true))
        assertEquals("payload", copy.readText())
        CodaBotStore.clearMessages(host)
        assertEquals(0, CodaBotAttachments.clean(host))
        assertEquals(1, CodaBotAttachments.clean(host, confirmed = true))
    }

    @Test
    fun reopeningSweepsExpiredOrphansButKeepsQuotedHistoryAndUnmanagedFiles() {
        val orphan = File(dir, "1700000000000-old")
        val quote = File(dir, "1700000000001-old")
        val unrelated = File(dir, "notes")
        for (file in listOf(orphan, quote, unrelated)) {
            file.writeText("payload")
            assertTrue(file.setLastModified(1_700_000_000_000))
        }
        val message = CodaBotMessage(fromUser = false, text = "ok", replyToText = quote.absolutePath)
        assertTrue(CodaBotStore.appendMessage(host, message))
        state.open()
        jobs.removeFirst().invoke()
        assertFalse(orphan.exists())
        assertEquals(setOf(quote, unrelated), dir.listFiles()!!.toSet())
    }
}
