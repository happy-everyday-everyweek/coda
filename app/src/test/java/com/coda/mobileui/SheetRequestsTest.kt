package com.coda.mobileui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SheetRequestsTest {
    private val denied = mutableListOf<Pair<Any, JSONObject>>()
    private val answers = mutableListOf<Pair<Any, JSONObject>>()
    private val requests =
        SheetRequests(
            denyPermission = { id, params -> denied += id to params },
            respond = { id, response -> answers += id to response },
        )

    @Test
    fun destroyDeniesVisibleClosingAndDeferredWithOriginalParamsAndDeclinesInputs() {
        val params = JSONObject().put("toolName", "write")
        val permission = requests.receive(1, params, question = false)!!
        val input = requests.receive(2, JSONObject(), question = true)!!
        val later = requests.receive(3, JSONObject(), question = false)!!
        val laterInput = requests.receive(4, JSONObject(), question = true)!!
        assertNull(requests.receive(1, params, question = false))
        assertTrue(requests.defer(later))
        assertTrue(requests.defer(laterInput))
        assertNull(requests.receive(3, JSONObject(), question = false))
        requests.destroy()
        // 晚到的退出回调、重复销毁和点击都不能再操作请求。
        assertFalse(requests.defer(input))
        assertFalse(requests.answer(permission, JSONObject().put("decision", "allow")))
        assertFalse(requests.answer(input, JSONObject().put("action", "accept")))
        requests.destroy()
        assertEquals(0, requests.deferredCount)
        assertNull(requests.resumeNext())
        assertEquals(listOf(1, 3), denied.map { it.first })
        assertSame(params, denied.first().second)
        assertSame(later.params, denied.last().second)
        assertEquals(listOf(2, 4), answers.map { it.first })
        answers.forEach { assertEquals("decline", it.second.getString("action")) }
    }

    @Test
    fun explicitReplyBeforeExitIsNeverSentTwiceOrDeclinedOnDestroy() {
        val permission = requests.receive("p", JSONObject(), question = false)!!
        val input = requests.receive("i", JSONObject(), question = true)!!
        val allow = JSONObject().put("decision", "allow")
        val accept = JSONObject().put("action", "accept")
        assertTrue(requests.answer(permission, allow))
        assertTrue(requests.answer(input, accept))
        assertFalse(requests.answer(permission, allow))
        assertFalse(requests.defer(input))
        requests.destroy()
        assertTrue(denied.isEmpty())
        assertEquals(listOf("p" to allow, "i" to accept), answers)
    }

    @Test
    fun normalDismissDefersInOrderAndOldSheetCannotAnswerReopenedRequest() {
        val first = requests.receive(1, JSONObject(), question = true)!!
        val second = requests.receive(2, JSONObject(), question = false)!!
        assertTrue(requests.defer(first))
        assertTrue(requests.defer(second))
        assertFalse(requests.defer(first))
        assertEquals(2, requests.deferredCount)
        val current = requests.resumeNext()!!
        assertEquals(1, current.id)
        assertFalse(requests.defer(first))
        assertFalse(requests.answer(first, JSONObject().put("action", "accept")))
        assertTrue(answers.isEmpty() && denied.isEmpty())
        assertTrue(requests.answer(current, JSONObject().put("action", "decline")))
        requests.destroy()
        assertEquals(listOf(1), answers.map { it.first })
        assertEquals(listOf(2), denied.map { it.first })
    }

    @Test
    fun reentrantCallbacksDuringDrainCannotAnswerAnotherPendingRequest() {
        lateinit var owner: SheetRequests
        lateinit var input: SheetRequests.Request
        var reentrantAnswer: Boolean? = null
        owner =
            SheetRequests(
                denyPermission = { _, _ ->
                    reentrantAnswer = owner.answer(input, JSONObject().put("action", "accept"))
                    owner.destroy()
                },
                respond = { id, response -> answers += id to response },
            )
        owner.receive("p", JSONObject(), question = false)
        input = owner.receive("i", JSONObject(), question = true)!!
        owner.destroy()
        assertEquals(false, reentrantAnswer)
        assertEquals("decline", answers.single().second.getString("action"))
        assertNull(owner.receive("late", JSONObject(), question = true))
        assertEquals("decline", answers.last().second.getString("action"))
        assertEquals(2, answers.size)
    }
}
