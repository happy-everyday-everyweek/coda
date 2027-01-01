package com.coda.mobileui

import android.os.Bundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ComposerDraftRestoreTest {
    private fun file(id: String) = ComposerDraft.Attachment(id, "/$id", "$id.pdf", "application/pdf", 20)

    private fun handle(id: String) = file(id).toJson().put("id", id)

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
