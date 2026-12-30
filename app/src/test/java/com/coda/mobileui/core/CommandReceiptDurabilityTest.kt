package com.coda.mobileui.core

import android.content.SharedPreferences
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy

class CommandReceiptDurabilityTest {
    private val method = NodeBridgeProtocol.METHOD_TURN_SEND

    private class FailingJournal : CommandReceiptJournal {
        private val disk = MemoryCommandReceiptJournal()
        var failing = false

        override fun load() = disk.load()

        override fun write(records: List<CommandReceipts.Record>) {
            check(!failing) { "storage unavailable" }
            disk.write(records)
        }
    }

    @Test
    fun failedBeginDoesNotDispatchOrEvictAndSameIdCanRetry() {
        val journal = FailingJournal()
        val receipts = CommandReceipts(capacity = 1, journal = journal)
        receipts.begin("old", method)
        receipts.complete("old", JSONObject())
        var upstreamCalls = 0

        fun dispatch() {
            if (receipts.begin("new", method) == null) {
                upstreamCalls++
                val stored = journal.load().single()
                assertEquals("new", stored.commandId)
                assertEquals(CommandReceipts.State.STARTED, stored.state)
            }
        }

        journal.failing = true
        assertThrows(IOException::class.java) { dispatch() }
        assertEquals(0, upstreamCalls)
        assertNull(receipts.get("new"))
        assertNull(CommandReceipts(journal = journal).get("new"))
        assertEquals(CommandReceipts.State.DONE, receipts.begin("old", method)?.state)

        journal.failing = false
        dispatch()
        dispatch()
        assertEquals(1, upstreamCalls)
        assertEquals(CommandReceipts.State.UNKNOWN, CommandReceipts(journal = journal).begin("new", method)?.state)
    }

    @Test
    fun falseCommitDoesNotLeavePhantomReceiptInSharedPreferences() {
        var staged: String? = null
        var cached: String? = null
        var durable: String? = null
        var commitOk = true
        val editor =
            proxy<SharedPreferences.Editor> { self, name, args ->
                when (name) {
                    "putString" -> {
                        staged = args!![1] as String?
                        self
                    }

                    "commit" -> {
                        // Android 在等写盘结果之前就更新了进程共享的缓存。
                        cached = staged
                        if (commitOk) durable = cached
                        commitOk
                    }

                    else -> {
                        error(name)
                    }
                }
            }
        val prefs =
            proxy<SharedPreferences> { _, name, _ ->
                when (name) {
                    "getString" -> cached
                    "edit" -> editor
                    else -> error(name)
                }
            }
        val journal = PrefsCommandReceiptJournal(prefs)
        val receipts = CommandReceipts(journal = journal)
        receipts.begin("old", method)
        receipts.complete("old", JSONObject())
        var upstreamCalls = 0

        fun dispatch() {
            if (receipts.begin("new", method) == null) upstreamCalls++
        }

        commitOk = false
        assertThrows(IOException::class.java) { dispatch() }
        assertEquals(0, upstreamCalls)
        assertEquals(durable, cached)
        assertNull(CommandReceipts(journal = journal).get("new"))
        assertNull(receipts.get("new"))

        commitOk = true
        dispatch()
        dispatch()
        assertEquals(1, upstreamCalls)
        assertEquals(CommandReceipts.State.STARTED, CommandReceipts.fromJsonArray(durable).last().state)
    }

    @Test
    fun bridgeRejectsBeforeDispatchAndReplaysOnlyAfterSuccessfulRetry() {
        val journal = FailingJournal()
        val receipts = CommandReceipts(journal = journal)
        val errors = mutableListOf<JSONObject>()
        val duplicates = mutableListOf<CommandReceipts.Record>()
        val upstream = mutableListOf<String>()

        fun dispatch(params: JSONObject) {
            val key = NodeBridge.beginCommand(receipts, 42, method, params, errors::add, duplicates::add) ?: return
            assertEquals(CommandReceipts.State.STARTED, journal.load().single { it.commandId == key }.state)
            upstream.add(key)
        }

        val params = JSONObject().put("commandId", "retry")
        journal.failing = true
        dispatch(params)
        dispatch(JSONObject())
        assertTrue(upstream.isEmpty())
        assertTrue(duplicates.isEmpty())
        assertEquals(2, errors.size)
        for (frame in errors) {
            assertEquals(42, frame.getInt("id"))
            val error = frame.getJSONObject("error")
            assertEquals(NodeBridgeProtocol.ERR_INTERNAL, error.getInt("code"))
            assertTrue(error.getString("message").contains("not executed"))
        }

        journal.failing = false
        dispatch(params)
        dispatch(params)
        assertEquals(listOf("retry"), upstream)
        assertEquals("retry", duplicates.single().commandId)
        dispatch(JSONObject())
        assertEquals(2, upstream.size)
        assertTrue(upstream.last().isNotBlank())
    }

    @Test
    fun failedTerminalWritesAreReportedAndRemainNonExecutable() {
        val journal = FailingJournal()
        val receipts = CommandReceipts(journal = journal)
        receipts.begin("success", method)
        receipts.begin("error", method)
        journal.failing = true
        assertFalse(receipts.complete("success", JSONObject()))
        assertFalse(receipts.fail("error", NodeBridgeProtocol.ERR_INTERNAL, "failed"))
        assertTrue(journal.load().all { it.state == CommandReceipts.State.STARTED })
        for (id in listOf("success", "error")) {
            assertEquals(CommandReceipts.State.UNKNOWN, receipts.begin(id, method)?.state)
            assertEquals(CommandReceipts.State.UNKNOWN, CommandReceipts(journal = journal).begin(id, method)?.state)
        }
        assertFalse(receipts.reconcile("success", JSONObject()))
        journal.failing = false
        assertTrue(receipts.reconcile("success", JSONObject()))
        assertEquals(CommandReceipts.State.DONE, CommandReceipts(journal = journal).get("success")?.state)
    }

    private inline fun <reified T> proxy(crossinline call: (Any, String, Array<out Any?>?) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { self, method, args ->
            call(self, method.name, args)
        } as T
}
