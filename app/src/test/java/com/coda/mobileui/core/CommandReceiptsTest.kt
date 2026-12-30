package com.coda.mobileui.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandReceiptsTest {
    @Test
    fun firstCommandStartsRecording() {
        val receipts = CommandReceipts(journal = MemoryCommandReceiptJournal())
        assertNull(receipts.begin("c1", NodeBridgeProtocol.METHOD_SESSION_NEW))
        val record = receipts.get("c1")
        assertEquals(CommandReceipts.State.STARTED, record?.state)
        assertEquals(NodeBridgeProtocol.METHOD_SESSION_NEW, record?.method)
    }

    @Test
    fun secondBeginWithSameIdIsNotExecuted() {
        val receipts = CommandReceipts(journal = MemoryCommandReceiptJournal())
        receipts.begin("c1", NodeBridgeProtocol.METHOD_TURN_SEND)
        val again = receipts.begin("c1", NodeBridgeProtocol.METHOD_TURN_SEND)
        assertNotNull(again)
        assertEquals(CommandReceipts.State.STARTED, again?.state)
    }

    @Test
    fun completedReceiptReplaysResult() {
        val receipts = CommandReceipts(journal = MemoryCommandReceiptJournal())
        receipts.begin("c1", NodeBridgeProtocol.METHOD_TURN_SEND)
        receipts.complete("c1", JSONObject().put("ok", true).put("sessionId", "s1"))
        val record = receipts.get("c1")
        assertEquals(CommandReceipts.State.DONE, record?.state)
        assertEquals("s1", record?.result()?.getString("sessionId"))
        assertNotNull(receipts.begin("c1", NodeBridgeProtocol.METHOD_TURN_SEND))
    }

    @Test
    fun blankCommandIdIsIgnored() {
        val receipts = CommandReceipts(journal = MemoryCommandReceiptJournal())
        assertNull(receipts.begin("", NodeBridgeProtocol.METHOD_TURN_SEND))
        receipts.complete("", JSONObject())
        assertEquals(0, receipts.size())
    }

    @Test
    fun leastRecentlyUsedEntryIsEvicted() {
        val receipts = CommandReceipts(journal = MemoryCommandReceiptJournal(), capacity = 2)
        receipts.begin("a", NodeBridgeProtocol.METHOD_TURN_SEND)
        receipts.begin("b", NodeBridgeProtocol.METHOD_TURN_SEND)
        receipts.get("a")
        receipts.begin("c", NodeBridgeProtocol.METHOD_TURN_SEND)
        assertNull(receipts.get("b"))
        assertNotNull(receipts.get("a"))
        assertNotNull(receipts.get("c"))
    }

    @Test
    fun errorReceiptKeepsCode() {
        val receipts = CommandReceipts(journal = MemoryCommandReceiptJournal())
        receipts.begin("e1", NodeBridgeProtocol.METHOD_TURN_SEND)
        receipts.fail("e1", NodeBridgeProtocol.ERR_INTERNAL, "boom")
        assertEquals(NodeBridgeProtocol.ERR_INTERNAL, receipts.get("e1")?.errorCode ?: 0)
        assertEquals("boom", receipts.get("e1")?.errorMessage)
        assertEquals(CommandReceipts.State.FAILED, receipts.get("e1")?.state)
    }

    @Test
    fun expiredReceiptIsDropped() {
        var now = 1_000L
        val receipts = CommandReceipts(journal = MemoryCommandReceiptJournal(), ttlMs = 100L, clock = { now })
        receipts.begin("old", NodeBridgeProtocol.METHOD_TURN_SEND)
        now += 101
        assertNull(receipts.get("old"))
        assertEquals(0, receipts.size())
    }

    @Test
    fun receiptJsonRoundTrips() {
        val record =
            CommandReceipts.Record(
                commandId = "c9",
                method = NodeBridgeProtocol.METHOD_TURN_SEND,
                state = CommandReceipts.State.DONE,
                resultJson = JSONObject().put("ok", true).toString(),
                startedAt = 12L,
                updatedAt = 34L,
            )
        val parsed = CommandReceipts.Record.fromJson(record.toJson())
        assertEquals(record, parsed)
        assertEquals(true, parsed?.result()?.getBoolean("ok"))
    }

    @Test
    fun corruptJournalIsIgnored() {
        assertTrue(CommandReceipts.fromJsonArray("not json").isEmpty())
        assertTrue(CommandReceipts.fromJsonArray(null).isEmpty())
    }
}

/** S2-0102：Android 收据状态与 canonical 状态机必须同名同义。 */
class ReceiptStateMappingTest {
    @Test
    fun androidNamesMapToCanonicalStates() {
        assertEquals("dispatched", CommandReceipts.State.STARTED.canonicalName)
        assertEquals("succeeded", CommandReceipts.State.DONE.canonicalName)
        assertEquals("failed", CommandReceipts.State.FAILED.canonicalName)
        assertEquals("unknown", CommandReceipts.State.UNKNOWN.canonicalName)
    }

    @Test
    fun canonicalRoundTrips() {
        for (state in CommandReceipts.State.values()) {
            assertEquals(state, CommandReceipts.State.fromCanonical(state.canonicalName))
        }
        assertEquals(CommandReceipts.State.STARTED, CommandReceipts.State.fromCanonical("accepted"))
        assertEquals(CommandReceipts.State.FAILED, CommandReceipts.State.fromCanonical("expired"))
        assertEquals(CommandReceipts.State.FAILED, CommandReceipts.State.fromCanonical("superseded"))
        assertNull(CommandReceipts.State.fromCanonical("RUNNING"))
        assertNull(CommandReceipts.State.fromCanonical(null))
    }
}
