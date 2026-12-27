package com.coda.mobileui.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingRpcTest {
    private val timers = mutableMapOf<Runnable, Long>()
    private val pending =
        PendingRpc({ timer, delay ->
            timers[timer] = delay
            true
        }, timers::remove)

    @Test
    fun `malformed frame times out only the unanswered request and ignores late reply`() {
        val results = mutableListOf<Boolean>()
        pending.register("1", 120_000) { ok, _ -> results += ok }
        pending.register("2", 120_000) { ok, _ -> results += ok }
        assertNull(RpcFrame.parse("{\"id\":1,\"result\":"))
        val response = RpcFrame.parse("{\"id\":2,\"result\":{}}")!!
        pending.remove(RpcFrame.idKey(response.get("id"))!!)!!(true, RpcFrame.payload(response))
        assertEquals(listOf(true), results)
        assertEquals(120_000L, timers.values.single())
        timers.keys.single().run()
        assertEquals(listOf(true, false), results)
        assertNull(pending.remove("1"))
        assertTrue(pending.keys.isEmpty())
        assertTrue(timers.isEmpty())
    }

    @Test
    fun `response wins timeout race and calls without deadlines are unaffected`() {
        val results = mutableListOf<Boolean>()
        pending.register("1", 10) { ok, _ -> results += ok }
        pending.register("2", null) { ok, _ -> results += ok }
        val timer = timers.keys.single()
        val reply = pending.remove("1")!!
        assertTrue(timers.isEmpty())
        timer.run()
        reply(true, JSONObject())
        assertEquals(listOf(true), results)
        assertFalse(pending.keys.isEmpty())
        pending.remove("2")!!(false, JSONObject())
        assertEquals(listOf(true, false), results)
    }
}
