package com.coda.mobileui

import com.coda.mobileui.SettingsStore.Companion.seenMarksToEvict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 已读标记按数量修剪的淘汰规则（#901）。
 *
 * 旧实现在计数分支里用「总数超限多少条」当删除名额，遇到当前 key 就 `continue` 跳过：
 * 跳过一条却没有补删，于是本次调用后库里短暂存在 `MAX_SEEN_MARKS + 1` 条；而且被跳过
 * 的当前 key 本来就在最新一档，真正该被删的是它旁边那条更旧的合法标记——用户重启后
 * 少一条「已完成」记录，且删哪条取决于 `prefs.all`（HashMap）的迭代顺序。
 *
 * 修复把淘汰判定抽成纯函数 [seenMarksToEvict]：当前 key 不占用其余条目的保留名额，
 * 时间戳相同时按 key 排序，因此淘汰结果与迭代顺序无关、可复现。
 */
class SettingsStoreSeenMarksEvictTest {
    private val current = "session_seen_current"

    @Test
    fun nothingEvictedWhileUnderLimit() {
        val marks = (1..10).associate { "session_seen_s$it" to it.toLong() } + (current to 999L)
        assertEquals(emptyList<String>(), seenMarksToEvict(marks, current, maxMarks = 500))
    }

    @Test
    fun exactlyAtLimitKeepsEverything() {
        // 其余 499 条 + 当前 1 条 = 500，正好等于上限，不该删任何东西。
        val marks = (1..499).associate { "session_seen_s$it" to it.toLong() } + (current to 999L)
        assertEquals(emptyList<String>(), seenMarksToEvict(marks, current, maxMarks = 500))
    }

    @Test
    fun evictsOldestWhenOneOverLimit() {
        // 其余 500 条 + 当前 1 条：总数 501，必须删掉最旧的一条，留下 500。
        val marks = (1..500).associate { "session_seen_s$it" to it.toLong() } + (current to 999L)
        assertEquals(listOf("session_seen_s1"), seenMarksToEvict(marks, current, maxMarks = 500))
    }

    @Test
    fun newSessionStillPrunesToTheLimitWhenOthersAreFull() {
        // 真实故障形态：新会话的 key 是本次调用刚 putLong 的，还没落盘，因此
        // `prefs.all`（也就是这里传入的 timestamps）里根本没有它。旧实现拿
        // 「已落盘总数」与上限比：500 条既不算超限，也就一条都不删，apply 之后
        // 库里变成 501 条（issue 里说的「短暂持有 MAX_SEEN_MARKS + 1 条」）。
        val others = (1..500).associate { "session_seen_s$it" to it.toLong() }
        val evicted = seenMarksToEvict(others, current, maxMarks = 500)
        assertEquals(listOf("session_seen_s1"), evicted)
        assertEquals(500, others.size + 1 - evicted.size)
    }

    @Test
    fun newSessionUnderTheLimitEvictsNothing() {
        // 边界：其余 499 条 + 未落盘的当前 1 条 = 500，正好到顶，不该删。
        val others = (1..499).associate { "session_seen_s$it" to it.toLong() }
        assertEquals(emptyList<String>(), seenMarksToEvict(others, current, maxMarks = 500))
    }

    @Test
    fun newSessionOverTheLimitEvictsTheExcessIncludingItself() {
        // 其余 510 条 + 未落盘的当前 1 条 = 511：删 11 条留 500。旧实现按 510 算
        // 超限、删 10 条，结果仍是 501 条。
        val others = (1..510).associate { "session_seen_s$it" to it.toLong() }
        val evicted = seenMarksToEvict(others, current, maxMarks = 500)
        assertEquals(11, evicted.size)
        assertEquals((1..11).map { "session_seen_s$it" }, evicted)
    }

    @Test
    fun evictsExactlyTheExcessCount() {
        val marks = (1..520).associate { "session_seen_s$it" to it.toLong() } + (current to 999L)
        val evicted = seenMarksToEvict(marks, current, maxMarks = 500)
        assertEquals(21, evicted.size)
        assertEquals((1..21).map { "session_seen_s$it" }, evicted)
    }

    @Test
    fun neverEvictsCurrentKeyEvenWhenItsStoredTimestampIsOldest() {
        // 当前 key 已落盘的时间戳可能很旧（同一条会话反复被看到），但调用方刚
        // putLong 覆盖了它，实际值是最新的：无论如何都不能把它算进淘汰候选。
        val marks = (1..500).associate { "session_seen_s$it" to (it + 1000).toLong() } + (current to 1L)
        val evicted = seenMarksToEvict(marks, current, maxMarks = 500)
        assertEquals(listOf("session_seen_s1"), evicted)
        assertTrue(current !in evicted)
    }

    @Test
    fun survivorCountIsExactlyTheLimit() {
        // 修复前：跳过当前 key 却仍按总数算名额，结果是 MAX + 1 条。
        val marks = (1..500).associate { "session_seen_s$it" to it.toLong() } + (current to 999L)
        val evicted = seenMarksToEvict(marks, current, maxMarks = 500)
        assertEquals(500, marks.size - evicted.size)
    }

    @Test
    fun tieBreaksByKeySoEvictionDoesNotDependOnMapOrder() {
        // 时间戳全相同：只按 key 决定先后，与 Map 的迭代顺序无关。
        val sameStamp = 7L
        val keys = (1..5).map { "session_seen_s$it" }
        val ascending = linkedMapOf(current to 99L).apply { keys.forEach { put(it, sameStamp) } }
        val descending = linkedMapOf(current to 99L).apply { keys.reversed().forEach { put(it, sameStamp) } }
        val expected = keys.sorted().take(2)
        assertEquals(expected, seenMarksToEvict(ascending, current, maxMarks = 4))
        assertEquals(expected, seenMarksToEvict(descending, current, maxMarks = 4))
    }

    @Test
    fun degenerateLimitKeepsOnlyCurrentKey() {
        // maxMarks = 1：其余条目的保留名额为 0，全部淘汰，只留当前 key。
        val marks = mapOf("session_seen_a" to 1L, "session_seen_b" to 2L, current to 3L)
        assertEquals(listOf("session_seen_a", "session_seen_b"), seenMarksToEvict(marks, current, maxMarks = 1))
    }

    @Test
    fun emptyStoreEvictsNothing() {
        assertEquals(emptyList<String>(), seenMarksToEvict(mapOf(current to 1L), current, maxMarks = 500))
        assertEquals(emptyList<String>(), seenMarksToEvict(emptyMap(), current, maxMarks = 500))
    }

    /**
     * 源码级守卫：`pruneSessionSeen` 的计数分支必须走 [seenMarksToEvict]。
     *
     * 只测纯函数挡不住「有人把逻辑又抄回 pruneSessionSeen、顺手把旧的 `continue`
     * 写法带回来」——那时纯函数还在、用例全绿，缺陷却复发了。
     */
    @Test
    fun `pruneSessionSeen 的计数分支复用淘汰判定`() {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var text: String? = null
        while (dir != null && text == null) {
            val candidate = File(dir, "app/src/main/java/com/coda/mobileui/SettingsStore.kt")
            if (candidate.isFile) text = candidate.readText()
            dir = dir.parentFile
        }
        assumeTrue("找不到 SettingsStore.kt 源码，跳过源码级守卫", text != null)

        val source = text!!
        val start = source.indexOf("private fun pruneSessionSeen(")
        assertTrue("SettingsStore.kt 里找不到 pruneSessionSeen()", start >= 0)
        // 按花括号配平取函数体：截到「下一个 private fun」会把伴生对象里的
        // seenMarksToEvict 定义也包进来，让「调用了它」的断言变成永真。
        val open = source.indexOf('{', start)
        assertTrue("pruneSessionSeen() 没有函数体", open >= 0)
        var depth = 0
        var close = -1
        for (i in open until source.length) {
            when (source[i]) {
                '{' -> {
                    depth++
                }

                '}' -> {
                    depth--
                    if (depth == 0) {
                        close = i
                        break
                    }
                }
            }
        }
        assertTrue("pruneSessionSeen() 的花括号不配平", close > open)
        val body = source.substring(open, close)

        assertTrue("#901：计数分支应调用 seenMarksToEvict()", body.contains("seenMarksToEvict("))
        assertTrue(
            "#901：不应再出现「跳过当前 key 却不补删」的旧写法",
            !body.contains("if (key == currentKey) continue"),
        )
    }
}
