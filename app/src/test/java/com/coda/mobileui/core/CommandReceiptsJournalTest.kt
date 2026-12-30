package com.coda.mobileui.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S2-0401：收据在执行前落盘，进程被杀重启后同一条命令不会执行第二遍。
 *
 * 这里用内存 journal 模拟「磁盘」：新建 [CommandReceipts] 等于进程重启，
 * 上一次写下的收据还在 journal 里。真机杀进程验收见 S2-0406。
 */
class CommandReceiptsJournalTest {
    @Test
    fun startedReceiptIsPersistedBeforeExecution() {
        val journal = MemoryCommandReceiptJournal()
        val receipts = CommandReceipts(journal = journal)
        assertNull(receipts.begin("c1", NodeBridgeProtocol.METHOD_TURN_SEND))
        val stored = journal.snapshot().firstOrNull { it.commandId == "c1" }
        // 命令还没执行完（还没 complete），但收据已经落盘：崩在这里重启也知道它可能发生过。
        assertEquals(CommandReceipts.State.STARTED, stored?.state)
        assertEquals(NodeBridgeProtocol.METHOD_TURN_SEND, stored?.method)
    }

    @Test
    fun restartTurnsUnfinishedReceiptIntoUnknown() {
        val journal = MemoryCommandReceiptJournal()
        val before = CommandReceipts(journal = journal)
        before.begin("c1", NodeBridgeProtocol.METHOD_TURN_SEND)

        // 进程被杀：新实例从同一份 journal 恢复。
        val after = CommandReceipts(journal = journal)
        val record = after.get("c1")
        assertEquals(CommandReceipts.State.UNKNOWN, record?.state)
        // 重投不执行：begin 返回已有记录，调用方据此走「核对上游」。
        val replay = after.begin("c1", NodeBridgeProtocol.METHOD_TURN_SEND)
        assertEquals(CommandReceipts.State.UNKNOWN, replay?.state)
    }

    @Test
    fun finishedReceiptSurvivesRestart() {
        val journal = MemoryCommandReceiptJournal()
        val before = CommandReceipts(journal = journal)
        before.begin("c1", NodeBridgeProtocol.METHOD_SESSION_NEW)
        before.complete("c1", JSONObject().put("ok", true).put("sessionId", "s1"))

        val after = CommandReceipts(journal = journal)
        val record = after.get("c1")
        assertEquals(CommandReceipts.State.DONE, record?.state)
        assertEquals("s1", record?.result()?.getString("sessionId"))
        assertNotNull(after.begin("c1", NodeBridgeProtocol.METHOD_SESSION_NEW))
    }

    @Test
    fun failedReceiptSurvivesRestart() {
        val journal = MemoryCommandReceiptJournal()
        val before = CommandReceipts(journal = journal)
        before.begin("c1", NodeBridgeProtocol.METHOD_TURN_STOP)
        before.fail("c1", NodeBridgeProtocol.ERR_INTERNAL, "boom")

        val after = CommandReceipts(journal = journal)
        assertEquals(CommandReceipts.State.FAILED, after.get("c1")?.state)
        assertEquals("boom", after.get("c1")?.errorMessage)
    }

    @Test
    fun reconcileSettlesUnknownReceipt() {
        val journal = MemoryCommandReceiptJournal()
        val before = CommandReceipts(journal = journal)
        before.begin("c1", NodeBridgeProtocol.METHOD_TURN_SEND)

        val after = CommandReceipts(journal = journal)
        after.reconcile("c1", JSONObject().put("ok", true))

        assertEquals(CommandReceipts.State.DONE, after.get("c1")?.state)
        // 核对结果也落盘：再重启还是 DONE，不会又变回未知。
        val again = CommandReceipts(journal = journal)
        assertEquals(CommandReceipts.State.DONE, again.get("c1")?.state)
        assertEquals(true, again.get("c1")?.result()?.getBoolean("ok"))
    }

    @Test
    fun expiredReceiptDoesNotResurrectAfterRestart() {
        var now = 1_000L
        val journal = MemoryCommandReceiptJournal()
        val before = CommandReceipts(ttlMs = 100L, journal = journal, clock = { now })
        before.begin("old", NodeBridgeProtocol.METHOD_TURN_SEND)
        now += 101

        val after = CommandReceipts(ttlMs = 100L, journal = journal, clock = { now })
        assertNull(after.get("old"))
        assertTrue(journal.snapshot().isEmpty())
    }

    @Test
    fun capacityIsEnforcedAcrossRestart() {
        val journal = MemoryCommandReceiptJournal()
        val before = CommandReceipts(capacity = 2, journal = journal)
        before.begin("a", NodeBridgeProtocol.METHOD_TURN_SEND)
        before.begin("b", NodeBridgeProtocol.METHOD_TURN_SEND)
        before.begin("c", NodeBridgeProtocol.METHOD_TURN_SEND)
        assertEquals(2, journal.snapshot().size)

        val after = CommandReceipts(capacity = 2, journal = journal)
        assertEquals(2, after.size())
        assertNull(after.get("a"))
    }

    @Test
    fun unknownWithoutJournalEntryIsNotDeduplicatedAgain() {
        // 没有 commandId 的命令不记收据：老客户端仍然能用，只是没有幂等保护。
        val journal = MemoryCommandReceiptJournal()
        val receipts = CommandReceipts(journal = journal)
        assertNull(receipts.begin("", NodeBridgeProtocol.METHOD_TURN_SEND))
        assertTrue(journal.snapshot().isEmpty())
    }
}
