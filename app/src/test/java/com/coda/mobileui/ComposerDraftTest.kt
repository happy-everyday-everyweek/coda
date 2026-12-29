package com.coda.mobileui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerDraftTest {
    private fun file(id: String) = ComposerDraft.Attachment(id, "/$id", "report.pdf", "application/pdf", 20)

    @Test
    fun `success removes only submitted files including when another was added during send`() {
        val draft = ComposerDraft("A")
        draft.attachments += file("first")
        val sent = requireNotNull(draft.beginSend("", null))
        draft.attachments += file("second")
        assertNull(draft.beginSend("duplicate", null))
        val files = requireNotNull(sent.files)
        assertEquals(1, files.length())
        assertEquals("/first", files.getJSONObject(0).getString("localPath"))
        assertTrue(draft.finish(sent, true))
        val next = requireNotNull(draft.beginSend("next", null))
        assertEquals(setOf("second"), next.attachmentIds)
        assertTrue(draft.finish(next, true))
        assertNull(requireNotNull(draft.beginSend("text only", null)).files)
    }

    @Test
    fun `failure keeps attachments for retry and old acknowledgements cannot consume a later send`() {
        val draft = ComposerDraft("A")
        draft.attachments += file("keep")
        val failed = requireNotNull(draft.beginSend("retry", null))
        draft.finish(failed, false)
        val retry = requireNotNull(draft.beginSend("retry", null))
        assertEquals(setOf("keep"), retry.attachmentIds)
        assertFalse(draft.finish(failed, true))
        assertEquals("keep", draft.attachments.single().id)
    }

    @Test
    fun `rejected workspace task leaves the same draft retryable with text and attachments`() {
        val draft = ComposerDraft("A")
        draft.attachments += file("keep")
        val text = "keep this text"
        val rejected = requireNotNull(draft.beginSend(text, null))

        // This is the rejection path used when Bg.tryRun cannot accept the task.
        assertTrue(draft.finish(rejected, false))
        assertEquals(text, rejected.text)
        assertEquals(setOf("keep"), draft.attachments.map { it.id }.toSet())

        val retry = requireNotNull(draft.beginSend(text, null))
        assertTrue(draft.owns(retry))
        assertEquals(text, retry.text)
        assertEquals(setOf("keep"), retry.attachmentIds)
    }

    @Test
    fun `chat switch drops the old files and a late acknowledgement cannot clear the new draft`() {
        val a = ComposerDraft("A")
        a.attachments += file("old")
        val sent = requireNotNull(a.beginSend("same text", null))
        val c = a.forSession("C")
        assertTrue(c.attachments.isEmpty())
        c.attachments += file("new")
        val next = requireNotNull(c.beginSend("same text", null))
        assertFalse(c.finish(sent, true))
        assertTrue(c.owns(next))
        assertEquals("new", c.attachments.single().id)
        assertEquals("C", next.sessionId)
    }

    @Test
    fun `switching sessions drops text and a late success cannot consume new input`() {
        val a = ComposerDraft("A").apply { text = "private to A" }
        val sent = requireNotNull(a.beginSend(a.text, null))
        assertSame(a, a.forSession("A"))
        val b = a.forSession("B")
        assertEquals("", b.text)
        b.text = "only B"
        assertFalse(b.finish(sent, true))
        assertEquals("only B", b.text)
        assertTrue(a.finish(sent, true))
        assertEquals("", a.text)
    }

    @Test
    fun `success leaves edits typed while the same session was sending`() {
        val draft = ComposerDraft("A").apply { text = "first" }
        val sent = requireNotNull(draft.beginSend(draft.text, null))
        draft.text = "second"
        assertTrue(draft.finish(sent, true))
        assertEquals("second", draft.text)
    }
}
