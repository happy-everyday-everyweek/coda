package com.coda.mobileui.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationDispatchTest {
    // tools/test_automation_dispatch.cjs 还会把同一组帧交给随包内核的真实协议校验器。
    private val frames = JSONObject(javaClass.getResourceAsStream("/automation-dispatch.json")!!.bufferedReader().use { it.readText() })
    private val row =
        JSONObject()
            .put("automation_id", "alarm")
            .put("target_task_id", "bound")
            .put("prompt", "report")
            .put("workspace_path", "/original")
            .put("workspace_key", "original-key")
            .put("model_selection", "{\"providerId\":\"example\",\"modelId\":\"test\"}")
    private val claim = AutomationDispatchClaim(row, "owner", "command")
    private val calls = mutableListOf<String>()
    private val results = mutableListOf<String?>()
    private val retries = mutableListOf<DispatchRetry>()
    private var inactive = true
    private var loseAck = false
    private var timer: Runnable? = null
    private val pending =
        PendingRpc({ task, _ ->
            timer = task
            true
        }, { timer = null })
    private var failure = "proto.sessionNotFound"
    private var resumeOk = true
    private var remainsCold = false
    private var stillOwned = true
    private val accepted = mutableSetOf<Pair<String, String>>()
    private val sessions = mutableListOf("foreground")

    private fun assertFrame(
        expected: JSONObject,
        actual: JSONObject,
    ) {
        assertEquals(expected.length(), actual.length())
        for (key in expected.keys()) {
            val value = expected.get(key)
            if (value is JSONObject) assertFrame(value, actual.getJSONObject(key)) else assertEquals(key, value, actual.get(key))
        }
    }

    private fun dispatch() {
        val sender =
            AutomationDispatch(claim) { method, params, callback ->
                calls += method
                val sid = params.getString("sessionId")
                assertEquals("bound", sid)
                val expected = frames.getJSONObject(method)
                if (method == "v4/command") expected.put("issuedAt", params.getLong("issuedAt"))
                assertFrame(expected, params)
                when (method) {
                    "session/resume" -> {
                        // 工作区覆盖只保存在会话内，不能被任务归属工作区 /original 覆盖。
                        assertFalse(params.has("workspace"))
                        if (resumeOk && !remainsCold) sessions += sid
                        callback(resumeOk, JSONObject())
                    }

                    "v4/command" -> {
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
                        val rpcId = calls.size.toString()
                        pending.register(rpcId, 120_000, callback)
                        if (!loseAck) pending.remove(rpcId)!!(true, ack)
                    }

                    else -> {
                        error("unexpected foreground operation: $method")
                    }
                }
            }
        sender.send(sender.target!!, { stillOwned }) { error, retry ->
            results += error
            retries += retry
        }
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
    fun `lost ACK times out without process exit and replay returns duplicate`() {
        inactive = false
        loseAck = true
        dispatch()
        assertTrue(results.isEmpty())
        timer!!.run()
        assertNotNull(results.single())
        assertEquals(DispatchRetry.SAME_COMMAND, retries.single())
        assertNull(pending.remove("1"))
        loseAck = false
        inactive = true
        dispatch()
        assertNull(results.last())
        assertEquals(1, accepted.size)
        assertEquals(listOf("v4/command", "v4/command"), calls)
    }

    @Test
    fun `cancelled queued input is a terminal failure and is not reissued`() {
        val sender =
            AutomationDispatch(claim) { _, _, callback ->
                val ack = JSONObject().put("commandId", claim.dispatchId).put("status", "failed")
                callback(true, ack.put("reasonCode", "fault.command.inputCancelled"))
            }
        sender.send("bound", { true }) { error, retry ->
            assertNotNull(error)
            retries += retry
        }
        assertEquals(DispatchRetry.NONE, retries.single())
    }

    @Test
    fun `unrelated rejection does not resume`() {
        failure = "guard.subagentReadOnly"
        dispatch()
        assertEquals(listOf("v4/command"), calls)
        assertNotNull(results.single())
        assertEquals(DispatchRetry.NEW_COMMAND, retries.single())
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
