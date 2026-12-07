package com.coda.mobileui.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话切换的代际校验。
 *
 * 场景一：当前打开 A，用户点冷会话 B（要先恢复），恢复期间用户又点了热会话 C。
 * B 的订阅回调晚到，不能把界面切回 B。
 *
 * 场景二（#857）：A→B→A 之后，属于旧 A 的迟到刷新回调与重新打开的 A 会话号相同，
 * 只看会话号分不开二者，必须靠代际拒绝。
 */
class SessionSwitchGuardTest {
    @Test
    fun `latest open wins`() {
        val guard = SessionSwitchGuard()
        val b = guard.begin("B")
        val c = guard.begin("C")
        assertFalse(guard.isCurrent(b))
        assertTrue(guard.isCurrent(c))
    }

    @Test
    fun `stale messages for the previous session are rejected`() {
        val guard = SessionSwitchGuard()
        val b = guard.begin("B")
        val c = guard.begin("C")
        assertFalse(guard.accepts(b, "B"))
        assertFalse(guard.accepts(c, "B"))
        assertTrue(guard.accepts(c, "C"))
    }

    @Test
    fun `reopening the same session invalidates the earlier attempt`() {
        val guard = SessionSwitchGuard()
        val first = guard.begin("A")
        val second = guard.begin("A")
        assertFalse(guard.isCurrent(first))
        assertTrue(guard.isCurrent(second))
    }

    @Test
    fun `a then b then a rejects the stale callback of the first a`() {
        val guard = SessionSwitchGuard()
        val oldA = guard.begin("A")
        val oldARefresh = guard.currentToken()
        guard.begin("B")
        val newA = guard.begin("A")
        // 旧 A 的刷新回调晚到：会话号相同，但代际已经不是最新。
        assertFalse(guard.accepts(oldARefresh, "A"))
        assertFalse(guard.accepts(oldA, "A"))
        // 重新打开的 A 自己的回调照常落地。
        assertTrue(guard.accepts(newA, "A"))
        assertTrue(guard.accepts(guard.currentToken(), "A"))
    }

    @Test
    fun `a token is only valid for the session it was issued for`() {
        val guard = SessionSwitchGuard()
        val token = guard.begin("A")
        assertFalse(guard.accepts(token, "B"))
        assertTrue(guard.accepts(token, "A"))
    }

    @Test
    fun `before any open no token is accepted`() {
        val guard = SessionSwitchGuard()
        assertFalse(guard.accepts(guard.currentToken(), "A"))
        // 打开过一次之后，打开前的 0 号代际依然不算数。
        guard.begin("A")
        assertFalse(guard.accepts(0L, "A"))
        assertTrue(guard.accepts(guard.currentToken(), "A"))
    }
}
