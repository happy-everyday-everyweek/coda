package com.coda.mobileui.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationDispatchTest {
    private val row =
        JSONObject()
            .put("automation_id", "alarm")
            .put("target_task_id", "bound")
            .put("prompt", "report")
            .put("workspace_path", "/original")
            .put("workspace_key", "original-key")
            .put("model_selection", "{\"modelId\":\"test\"}")
    private val claim = AutomationDispatchClaim(row, "owner", "command")
    private val calls = mutableListOf<String>()
    private val results = mutableListOf<String?>()
    private var inactive = true
    private var dropAck = false
    private var failure = "proto.sessionNotFound"
    private var resumeOk = true
    private var remainsCold = false
    private var stillOwned = true
    private val accepted = mutableSetOf<Pair<String, String>>()
    private val sessions = mutableListOf("foreground")

    private fun dispatch(attempt: AutomationDispatchClaim = claim) {
        val sender =
            AutomationDispatch(attempt) { method, params, callback ->
                calls += method
                val sid = params.getString("sessionId")
                assertEquals("bound", sid)
                when (method) {
                    "session/resume" -> {
                        val workspace = params.getJSONObject("workspace")
                        assertEquals("/original", workspace.getString("workspacePath"))
                        assertEquals("original-key", workspace.getString("workspaceKey"))
                        if (resumeOk && !remainsCold) sessions += sid
                        callback(resumeOk, JSONObject())
                    }

                    "v4/command" -> {
                        assertEquals("sendText", params.getString("type"))
                        val payload = params.getJSONObject("payload")
                        assertEquals("report", payload.getString("text"))
                        assertEquals("alarm", payload.getString("automationId"))
                        assertEquals("test", payload.getJSONObject("modelSelection").getString("modelId"))
                        val key = sid to params.getString("commandId")
                        val ack = JSONObject().put("commandId", key.second)
                        when {
                            key in accepted -> {
                                ack.put("status", "duplicate")
                            }

                            inactive && sid !in sessions -> {
                                ack.put("status", "rejected").put("reasonCode", failure)
                            }

                            else -> {
                                accepted += key
                                ack.put("status", "accepted")
                            }
                        }
                        if (!dropAck) callback(true, ack)
                    }

                    else -> {
                        error("unexpected foreground operation: $method")
                    }
                }
            }
        sender.send(sender.target!!, { stillOwned }) { error, _ -> results += error }
    }

    @Test
    fun `cold target resumes once while another chat stays open`() {
        dispatch()
        assertEquals(listOf("v4/command", "session/resume", "v4/command"), calls)
        assertEquals(listOf("foreground", "bound"), sessions)
        assertNull(results.single())
        assertEquals(setOf("bound" to "command"), accepted)
    }

    @Test
    fun `restart after lost ACK replays same command instead of accepting twice`() {
        inactive = false
        dropAck = true
        dispatch()
        assertTrue(results.isEmpty())
        dropAck = false
        inactive = true
        dispatch(claim.copy(ownerId = "replacement"))
        assertNull(results.single())
        assertEquals(1, accepted.size)
        assertEquals(listOf("v4/command", "v4/command"), calls)
    }

    @Test
    fun `unrelated rejection does not resume`() {
        failure = "guard.subagentReadOnly"
        dispatch()
        assertEquals(listOf("v4/command"), calls)
        assertNotNull(results.single())
    }

    @Test
    fun `failed resume stops the attempt`() {
        resumeOk = false
        dispatch()
        assertEquals(listOf("v4/command", "session/resume"), calls)
        assertNotNull(results.single())
    }

    @Test
    fun `another inactive response never resumes twice`() {
        remainsCold = true
        dispatch()
        assertEquals(listOf("v4/command", "session/resume", "v4/command"), calls)
        assertNotNull(results.single())
        assertTrue(accepted.isEmpty())
    }

    @Test
    fun `lost ACK after creating an unbound session reuses that session`() {
        row.remove("target_task_id")
        row.put("dispatch_session_id", "bound")
        dispatch()
        assertEquals(setOf("bound" to "command"), accepted)
    }

    @Test
    fun `pause during resume cancels retry`() {
        stillOwned = false
        dispatch()
        assertEquals(listOf("v4/command", "session/resume"), calls)
        assertNotNull(results.single())
        assertTrue(accepted.isEmpty())
    }
}
