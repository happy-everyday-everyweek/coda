package com.coda.mobileui

import android.os.Bundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ComposerDraftRestoreTest {
    private fun file(
        id: String,
        name: String = "$id.pdf",
    ) = ComposerDraft.Attachment(id, "/$id", name, "application/pdf", 20)

    private fun handle(id: String) = file(id).toJson().put("id", id)

    @Test
    fun exactEncodedBudgetKeepsTheWholeLongOriginalName() {
        val draft = ComposerDraft("session")
        val overhead = handle("first").toString().length + handle("last").put("filename", "").toString().length
        val name = "长".repeat(64_000 - overhead)
        draft.attachments = listOf(file("first"), file("last", name))
        val saved = draft.save()
        assertEquals(64_000, saved.getStringArrayList("files").orEmpty().sumOf { it.length })
        val restored = ComposerDraft.restore(saved)
        assertEquals(0, restored.omittedAttachmentCount)
        assertEquals(name, restored.attachments.last().name)
        assertNotNull(restored.beginSend("", null))
    }

    @Test
    fun escapedFirstNameOverBudgetBlocksTextOnlySend() {
        val draft = ComposerDraft("session")
        draft.text = "files"
        draft.attachments = listOf(file("first", "\"".repeat(32_000)), file("last"))
        val restored = ComposerDraft.restore(draft.save())
        assertEquals(2, restored.omittedAttachmentCount)
        assertTrue(restored.attachments.isEmpty())
        assertNull(restored.beginSend(restored.text, null))
    }

    @Test
    fun truncatedDraftCannotSendItsPrefixEvenAfterAnotherRestore() {
        val original = ComposerDraft("session")
        original.text = "see attached"
        val large = file("large", "长".repeat(64_000))
        original.attachments = listOf(file("first"), large, file("last"))
        val restored = ComposerDraft.restore(original.save())
        assertEquals(2, restored.omittedAttachmentCount)
        val again = ComposerDraft.restore(restored.save())
        assertEquals(2, again.omittedAttachmentCount)
        assertEquals(listOf("first"), again.attachments.map { it.id })
        assertNull(again.beginSend(again.text, null))
        again.confirmRestoredAttachments()
        val confirmed = ComposerDraft.restore(again.save())
        assertEquals(0, confirmed.omittedAttachmentCount)
        assertEquals(setOf("first"), confirmed.beginSend(confirmed.text, null)?.attachmentIds)
    }

    @Test
    fun damagedHandlesDoNotPreventRestoringOtherFilesOrText() {
        val original = ComposerDraft("session")
        original.text = "draft"
        original.workspace = "/work"
        val saved = original.save()
        val handles =
            arrayListOf(
                handle("first").toString(),
                handle("truncated").toString().dropLast(1),
                handle("old").apply { remove("localPath") }.toString(),
                handle("bad-id").put("id", 42).toString(),
                handle("bad-size").put("sizeBytes", "unknown").toString(),
                handle("negative").put("sizeBytes", -1).toString(),
                handle("fraction").put("sizeBytes", 1.5).toString(),
                handle("last").put("sizeBytes", 5_000_000_000L).toString(),
            )
        saved.putStringArrayList("files", handles)
        val state = ComposerState()
        state.restore(saved, "session")
        val draft = state.current.value
        assertEquals(0, draft.omittedAttachmentCount)
        assertEquals("session", draft.sessionId)
        assertEquals("draft", draft.text)
        assertEquals("/work", draft.workspace)
        assertEquals(listOf("first", "last"), draft.attachments.map { it.id })
        assertEquals(listOf(20L, 5_000_000_000L), draft.attachments.map { it.sizeBytes })
    }

    @Test
    fun validDraftRoundTripsAllAttachmentFields() {
        val original = ComposerDraft("session", "origin")
        original.attachments = listOf(file("first"), file("second"))
        val restored = ComposerDraft.restore(original.save())
        assertEquals("origin", restored.origin)
        assertEquals(listOf("first", "second"), restored.attachments.map { it.id })
        assertEquals(listOf("/first", "/second"), restored.attachments.map { it.path })
        assertEquals(listOf("first.pdf", "second.pdf"), restored.attachments.map { it.name })
        assertEquals(listOf("application/pdf", "application/pdf"), restored.attachments.map { it.mime })
        assertEquals(listOf(20L, 20L), restored.attachments.map { it.sizeBytes })
    }

    @Test
    fun emptyAndMissingHandleListsRestoreWithoutAttachments() {
        assertTrue(ComposerDraft.restore(Bundle()).attachments.isEmpty())
        assertTrue(ComposerDraft.restore(ComposerDraft().save()).attachments.isEmpty())
    }
}
