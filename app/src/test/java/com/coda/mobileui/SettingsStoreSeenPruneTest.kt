package com.coda.mobileui

import com.coda.mobileui.SettingsStore.Companion.seenMarksToPruneAgainstLive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 已读标记按实时会话集合修剪（OCR #900）。
 *
 * 旧实现的判定只看「key 里的会话 id 是否在传入列表里」：调用方传了一份**过期**的
 * 非空快照（冷启动读缓存、启动早期列表未回填）时，快照之后才存在的会话标记会被
 * 整批删掉，未读/已完成徽标全部复活。修复后由调用方声明快照新鲜度，过期快照退化为
 * 按数量修剪；这里把该判定单独钉住，避免以后又把「非空就按集合删」写回来。
 */
class SettingsStoreSeenPruneTest {
    // 与 SettingsStore.KEY_SESSION_SEEN 一致；测试直接构造存储 key。
    private val prefix = "session_seen_"

    private fun key(id: String): String = prefix + id

    @Test
    fun staleSnapshotIsNotUsedToDeleteMarks() {
        // #900 的故障形态：列表里有 a、c，但 b 的标记是列表过期后写入的。
        val seen = listOf(key("a"), key("b"), key("c"))
        assertNull(seenMarksToPruneAgainstLive(seen, listOf("a", "c"), liveSessionIdsFresh = false, currentKey = key("b")))
    }

    @Test
    fun freshSnapshotDeletesOnlyMarksOutsideLive() {
        val seen = listOf(key("a"), key("b"), key("c"))
        assertEquals(
            listOf(key("b")),
            seenMarksToPruneAgainstLive(seen, listOf("a", "c"), liveSessionIdsFresh = true, currentKey = key("a")),
        )
    }

    @Test
    fun currentSessionIsNeverDeletedEvenIfSnapshotMissesIt() {
        // 新会话刚创建、列表尚未回填：当前 key 不在快照里，也不能删。
        val seen = listOf(key("current"), key("gone"))
        assertEquals(
            listOf(key("gone")),
            seenMarksToPruneAgainstLive(seen, listOf("other"), liveSessionIdsFresh = true, currentKey = key("current")),
        )
    }

    @Test
    fun emptySnapshotFallsBackToCountPrune() {
        // 空列表当「未知」（OCR #820）：不能按空集把所有标记清光。
        assertNull(seenMarksToPruneAgainstLive(listOf(key("a")), emptyList(), liveSessionIdsFresh = true, currentKey = key("a")))
    }

    @Test
    fun nullSnapshotFallsBackToCountPrune() {
        assertNull(seenMarksToPruneAgainstLive(listOf(key("a")), null, liveSessionIdsFresh = true, currentKey = key("a")))
    }

    @Test
    fun liveSnapshotCoveringEveryKeyDeletesNothing() {
        val seen = listOf(key("a"), key("b"))
        assertEquals(
            emptyList<String>(),
            seenMarksToPruneAgainstLive(seen, listOf("a", "b"), liveSessionIdsFresh = true, currentKey = key("a")),
        )
    }

    @Test
    fun membershipIsExactAfterStrippingThePrefix() {
        // 不能再出现「a 在 live 里，所以 session_seen_ab 也留下」的前缀误判。
        assertEquals(
            listOf(key("ab")),
            seenMarksToPruneAgainstLive(listOf(key("a"), key("ab")), listOf("a"), liveSessionIdsFresh = true, currentKey = key("a")),
        )
    }
}
