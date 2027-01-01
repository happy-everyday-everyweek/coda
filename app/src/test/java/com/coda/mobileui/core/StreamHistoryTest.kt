package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamHistoryTest {
    private fun rows(vararg ids: String) = ids.map { ZMessage(it, "assistant") }

    @Test
    fun tailReplacesMutableLastRowsAndFallsBackOnGapsOrUnstableIds() {
        val previous = rows("1", "2", "3")
        val tail = rows("2", "3", "4")
        val merged = requireNotNull(mergeMessageTail(previous, tail, 3))
        assertEquals(listOf("1", "2", "3", "4"), merged.map { it.id })
        assertSame(previous.first(), merged.first())
        assertSame(tail[1], merged[2])
        assertNull(mergeMessageTail(previous, rows("4", "5", "6"), 3))
        assertNull(mergeMessageTail(previous, rows("2", "4", "5"), 3))
        assertNull(mergeMessageTail(previous, rows("3", "synthetic-1", "4"), 3))
        assertNull(mergeMessageTail(previous, rows("3", "4", "4"), 3))
        assertEquals(emptyList<ZMessage>(), mergeMessageTail(previous, emptyList(), 3))
    }

    @Test
    fun reasoningAndTextShareUtf8BudgetAcrossIds() {
        val budget = StreamBudget(8)
        assertTrue(budget.accept("字", "x", false))
        assertTrue(budget.accept("🤖", "y", false))
        assertFalse(budget.accept("字", "x", false))
        assertFalse(budget.accept("x", "new", true))
    }

    @Test
    fun projectionChargesUtf8SnapshotPrefixesAndNeverPublishesPartialChannels() {
        val row = ZMessage("x", "assistant")
        row.parts += ZPart.Text("a")
        row.parts += ZPart.Reasoning("想")
        row.parts += ZPart.Text("🤖")
        // 行 257，正文前缀 5 + 增量 1，思考增量 1；剩下 2 字节装不下思考前缀。
        val stream = StreamProjection(StreamBudget(266))
        stream.reset(listOf(row), 10)
        assertTrue(stream.append("x", "b", isReasoning = false, seq = 11))
        assertEquals("a🤖b", stream.text["x"].toString())
        assertFalse(stream.append("x", "!", isReasoning = true, seq = 12))
        assertTrue(stream.exhausted)
        assertNull(stream.reasoning["x"])
        assertFalse(stream.append("x", "c", isReasoning = false, seq = 13))
        assertEquals("a🤖b", stream.text["x"].toString())
    }

    @Test
    fun byteCacheEvictsLeastRecentlyUsedAcrossSessions() {
        val cache = AttachmentByteCache(5)
        val a = "one" to "ref"
        val b = "two" to "ref"
        val c = "one" to "other"
        cache[a] = ByteArray(2)
        cache[b] = ByteArray(3)
        assertEquals(2, cache[a]?.size)
        cache[c] = ByteArray(2)
        assertNull(cache[b])
        assertEquals(2, cache[a]?.size)
        cache[c] = ByteArray(6)
        assertNull(cache[c])
    }
}
