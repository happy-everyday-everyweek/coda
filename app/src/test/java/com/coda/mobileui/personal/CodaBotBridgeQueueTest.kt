package com.coda.mobileui.personal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor

class CodaBotBridgeQueueTest {
    private class Bridge(
        var terminated: Boolean = false,
        val failure: Throwable? = null,
    )

    // 手动推进 FIFO，不依赖线程调度和 sleep。
    private val delayed = ArrayDeque<Runnable>()
    private val pending = ArrayDeque<Runnable>()
    private val events = mutableListOf<String>()
    private val errors = mutableListOf<Throwable>()
    private val queue =
        CodaBotBridgeQueue(
            executor = Executor { pending.addLast(it) },
            scheduleRecheck = { delayed.addLast(it) },
            closeBridge = { bridge: Bridge ->
                events += "close"
                bridge.failure?.let { throw it }
            },
            isTerminated = { it.terminated },
        )

    private fun drain() {
        while (pending.isNotEmpty()) pending.removeFirst().run()
    }

    private fun nextGeneration() =
        queue.Generation {
            events += "create new"
            Bridge()
        }

    @Test
    fun firstEventCreatesOnceAndLateEventsCannotReopenAfterClose() {
        val old =
            queue.Generation {
                events += "create old"
                Bridge(terminated = true)
            }
        val next = nextGeneration()
        old.submit(errors::add) { events += "event" }
        old.submit(errors::add) { events += "send" }
        old.close(errors::add)
        next.submit(errors::add) { events += "new event" }
        old.submit(errors::add) { events += "late event" }
        old.close(errors::add)
        drain()

        assertEquals(listOf("create old", "event", "send", "close", "create new", "new event"), events)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun timedOutCloseBlocksNewFactoryUntilActualTermination() {
        val owner = Bridge(failure = IllegalStateException("join timed out"))
        val old = queue.Generation { owner }
        val next = nextGeneration()
        old.submit(errors::add) { events += "send" }
        old.close(errors::add)
        next.submit(errors::add) { events += "unsafe event" }
        old.submit(errors::add) { events += "late event" }
        drain()

        assertEquals(listOf("send", "close"), events)
        assertEquals(2, errors.size)
        assertEquals(owner.failure, errors.first())
        owner.terminated = true
        next.submit(errors::add) { events += "new send" }
        drain()
        assertEquals(listOf("send", "close", "create new", "new send"), events)
        assertEquals(2, errors.size)
    }

    @Test
    fun failedStopWithDeadThreadDoesNotPoisonQueue() {
        val owner = Bridge(terminated = true, failure = IllegalStateException("stop failed"))
        val old = queue.Generation { owner }
        old.submit(errors::add) { events += "send" }
        old.close(errors::add)
        nextGeneration().submit(errors::add) { events += "event" }
        drain()

        assertEquals(listOf("send", "close", "create new", "event"), events)
        assertEquals(listOf(owner.failure), errors)
    }

    @Test
    fun timeoutRechecksAndReleasesAfterExitEvenWithoutAnotherSubmit() {
        val owner = Bridge()
        var releases = 0
        val old = queue.Generation(onReleased = { releases++ }) { owner }
        old.submit(errors::add) {}
        old.close(errors::add)
        drain()
        delayed.removeFirst().run()
        assertEquals(0, releases)
        assertEquals(1, errors.size)
        owner.terminated = true
        delayed.removeFirst().run()
        assertEquals(1, releases)
        assertTrue(delayed.isEmpty())
        assertEquals(listOf("close"), events)
    }

    @Test
    fun staleRecheckCannotReleaseReplacementOwner() {
        val owner = Bridge()
        val old = queue.Generation { owner }
        old.submit(errors::add) {}
        old.close(errors::add)
        drain()
        owner.terminated = true
        nextGeneration().submit(errors::add) { events += "new send" }
        drain()
        delayed.removeFirst().run()
        assertTrue(delayed.isEmpty())
        nextGeneration().submit(errors::add) { events += "unsafe" }
        drain()
        assertEquals(listOf("close", "create new", "new send"), events)
        assertEquals(2, errors.size)
    }
}
