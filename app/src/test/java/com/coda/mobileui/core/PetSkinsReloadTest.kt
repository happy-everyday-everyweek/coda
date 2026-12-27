package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** 主线程时钟与后台队列分开推进，复现冷却期结束后仍在等 IO 的慢请求。 */
class PetSkinsReloadTest {
    private val clawd = PetSkins.placeholder.copy(palette = mapOf("a" to "#ffffff"))
    private val sprig = clawd.copy(id = "sprig")
    private val custom = clawd.copy(id = "custom")
    private var clock = 1_000L
    private var catalog = PetSkins.Catalog(emptyList(), failedAt = clock)
    private val main = mutableListOf<Pair<Long, () -> Unit>>()
    private val background = ArrayDeque<() -> Unit>()
    private var rejected = 0
    private var submissions = 0
    private val reload =
        PetSkins.Reload(
            current = { catalog },
            now = { clock },
            post = { delay, task -> main += (clock + delay) to task },
            submit = { task ->
                submissions++
                val accepted = submissions > rejected
                if (accepted) background.addLast(task)
                accepted
            },
        )

    private fun advance(ms: Long) {
        val end = clock + ms
        while (true) {
            val next = main.minByOrNull { it.first } ?: break
            if (next.first > end) break
            main.remove(next)
            clock = next.first
            next.second()
        }
        clock = end
    }

    private fun bind(
        id: String,
        cancelled: () -> Boolean = { false },
    ): List<PetSkin> {
        val received = mutableListOf<PetSkin>()
        reload.bind(id, cancelled, { received += it }) {
            catalog = PetSkins.Catalog(listOf(clawd, sprig, custom), failedAt = 0L)
        }
        return received
    }

    @Test
    fun slowReloadReachesAllLiveWaitersOnce() {
        val first = bind(clawd.id)
        val second = bind(sprig.id)
        advance(4_999)
        assertEquals(0, submissions)
        advance(1)
        assertEquals(1, submissions)
        advance(501) // 旧实现会在 5.5s 把第二个请求的最后一次轮询耗尽。
        val late = bind(sprig.id)
        var cancelled = false
        val stale = bind(clawd.id) { cancelled }
        advance(5_000)
        assertEquals(1, submissions)
        background.removeFirst()()
        assertEquals(listOf(PetSkins.placeholder), first)
        cancelled = true
        advance(0)
        assertEquals(listOf(PetSkins.placeholder, clawd), first)
        assertEquals(listOf(PetSkins.placeholder, sprig), second)
        assertEquals(second, late)
        assertEquals(listOf(PetSkins.placeholder), stale)
        assertTrue(main.isEmpty() && background.isEmpty())
    }

    @Test
    fun customFallbackIsTemporaryButExactHitsStayFast() {
        catalog = PetSkins.Catalog(listOf(custom), failedAt = clock)
        assertSame(custom, bind(custom.id).single())
        assertTrue(main.isEmpty() && background.isEmpty())
        val first = bind(clawd.id)
        assertSame(custom, first.single())
        advance(4_999)
        assertEquals(0, submissions)
        advance(1)
        val second = bind(sprig.id)
        assertEquals(1, submissions)
        background.removeFirst()()
        advance(0)
        assertEquals(listOf(custom, clawd), first)
        assertEquals(listOf(custom, sprig), second)
        assertSame(clawd, bind("deleted").single())
        assertTrue(main.isEmpty() && background.isEmpty())
    }

    @Test
    fun rejectionIsBoundedAndDoesNotClaimAnotherCooldown() {
        advance(5_000)
        rejected = 4
        val first = bind(sprig.id)
        advance(1_500)
        assertEquals(4, submissions)
        assertTrue(main.isEmpty() && background.isEmpty())
        val next = bind(sprig.id)
        background.removeFirst()()
        advance(0)
        assertEquals(listOf(PetSkins.placeholder), first)
        assertEquals(listOf(PetSkins.placeholder, sprig), next)
    }

    @Test
    fun failedReloadDoesNotLoopOrBlockTheNextBind() {
        advance(5_000)
        // 本次请求只给一次兜底，不要因刷新后仍然降级而递归重试。
        catalog = PetSkins.Catalog(listOf(custom), failedAt = 1_000L)
        val first = mutableListOf<PetSkin>()
        reload.bind(clawd.id, { false }, { first += it }) {
            catalog = PetSkins.Catalog(listOf(custom), failedAt = clock)
        }
        background.removeFirst()()
        advance(0)
        assertSame(custom, first.single())
        assertTrue(main.isEmpty())
        val second = bind(clawd.id)
        advance(4_999)
        assertEquals(1, submissions)
        advance(1)
        background.removeFirst()()
        advance(0)
        assertEquals(listOf(custom, clawd), second)
        assertSame(custom, first.single())
    }

    @Test
    fun cancelledWaitersDoNotTriggerIo() {
        var cancelled = false
        bind(clawd.id) { cancelled }
        cancelled = true
        advance(5_000)
        assertEquals(0, submissions)
        assertTrue(main.isEmpty())
    }
}
