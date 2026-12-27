package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

class AutomationWeeklyScheduleTest {
    private val zone = ZoneId.systemDefault()

    private fun at(
        date: LocalDate,
        hour: Int,
    ): Long = ZonedDateTime.of(date, java.time.LocalTime.of(hour, 0), zone).toInstant().toEpochMilli()

    @Test
    fun `Sunday zero and Monday are ordered by earliest future instant`() {
        val sunday = LocalDate.of(2026, 1, 4)
        val anchor = at(sunday, 8)
        val ruleJson = AutomationSchedule.buildIntervalRule("weekly", 1, "0 9 * * 0,1", anchor)
        val rule = AutomationSchedule.parseRule(ruleJson.toString())!!

        assertEquals(listOf(0, 1), rule.weekdays)
        // The Sunday occurrence has already passed; Monday of the next interval
        // week must win over the following Sunday.
        assertEquals(at(sunday.plusDays(1), 9), AutomationSchedule.computeRuleNext(rule, at(sunday, 10)))
    }

    @Test
    fun `Sunday seven alias is normalized and does not skip Monday`() {
        val sunday = LocalDate.of(2026, 1, 4)
        val anchor = at(sunday, 8)
        val ruleJson = AutomationSchedule.buildIntervalRule("weekly", 1, "0 9 * * 1,7", anchor)
        val rule = AutomationSchedule.parseRule(ruleJson.toString())!!

        assertEquals(listOf(0, 1), rule.weekdays)
        assertEquals(at(sunday.plusDays(1), 9), AutomationSchedule.computeRuleNext(rule, at(sunday, 10)))
    }
}
