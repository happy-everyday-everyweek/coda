package com.coda.mobileui.core

import com.coda.mobileui.ComposerDraft
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** A 仍在屏幕上，创建 B。手动放行订阅，模拟内核异步响应和用户中途切到 C。 */
class NewSessionRequestTest {
    private val guard = SessionSwitchGuard().apply { begin("A") }
    private val request = NewSessionRequest("plan", guard)
    private val draft = ComposerDraft()
    private val created = JSONObject().put("session", JSONObject().put("sessionId", "B"))
    private var active = "A"
    private var subscribed: ((Boolean) -> Unit)? = null
    private var result: Boolean? = null
    private val sends = mutableListOf<Triple<String?, String, String>>()

    private fun create(body: JSONObject = created) {
        draft.attachments += ComposerDraft.Attachment("id", "/file", "file", "text/plain", 12)
        val turn = requireNotNull(draft.beginSend("first", request))
        assertNull(turn.sessionId)
        request.openCreated(body, { active }, { id, token, callback ->
            assertEquals("B", id)
            assertTrue(guard.accepts(token, id))
            subscribed = callback
        }) { ok, _ ->
            result = ok
            if (ok) {
                sends += Triple(turn.sessionId, turn.text, requireNotNull(turn.files).getJSONObject(0).getString("localPath"))
            }
            draft.finish(turn, ok)
        }
    }

    @Test
    fun `the first turn waits for B and keeps both its text and file`() {
        create(JSONObject().put("snapshot", created))
        assertNull(result)
        assertTrue(sends.isEmpty())
        assertEquals("A", active)
        draft.attachments += ComposerDraft.Attachment("new", "/next", "file", "text/plain", 12)
        active = "B"
        assertSame(draft, draft.forSession(active))
        requireNotNull(subscribed)(true)
        assertEquals(true, result)
        assertEquals(listOf(Triple("B", "first", "/file")), sends)
        assertEquals("new", draft.attachments.single().id)
    }

    @Test
    fun `failed subscription keeps the draft and the created workspace without sending to A`() {
        create()
        requireNotNull(subscribed)(false)
        assertEquals(false, result)
        assertTrue(sends.isEmpty())
        assertTrue(request.created)
        assertEquals("id", draft.attachments.single().id)
    }

    @Test
    fun `a successful callback with A still active cannot send`() {
        create()
        requireNotNull(subscribed)(true)
        assertEquals(false, result)
        assertTrue(sends.isEmpty())
    }

    @Test
    fun `opening C while create is in flight prevents even subscribing to B`() {
        val token = guard.begin("C")
        active = "C"
        create()
        assertTrue(guard.accepts(token, "C"))
        assertNull(subscribed)
        assertEquals(false, result)
        assertTrue(sends.isEmpty())
    }

    @Test
    fun `opening C while B subscribes never delivers to C`() {
        create()
        guard.begin("C")
        active = "C"
        requireNotNull(subscribed)(true)
        assertEquals(false, result)
        assertTrue(sends.isEmpty())
    }

    @Test
    fun `a newer blank draft cancels even if B has just become active`() {
        create()
        active = "B"
        guard.begin(null)
        requireNotNull(subscribed)(true)
        assertEquals(false, result)
        assertTrue(sends.isEmpty())
    }

    @Test
    fun `a create response naming A cannot reuse the original session`() {
        create(JSONObject().put("session", JSONObject().put("sessionId", "A")))
        assertNull(subscribed)
        assertEquals(false, result)
        assertTrue(sends.isEmpty())
    }

    @Test
    fun `missing created id is not success`() {
        create(JSONObject())
        assertNull(subscribed)
        assertEquals(false, result)
        assertTrue(sends.isEmpty())
    }
}
