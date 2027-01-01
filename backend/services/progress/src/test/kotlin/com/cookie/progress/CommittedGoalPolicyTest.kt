package com.cookie.progress

import com.cookie.contracts.calendar.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.time.*

class CommittedGoalPolicyTest {
    private val date = LocalDate.parse("2026-12-14")
    private val midnight = date.atStartOfDay(ZoneOffset.UTC).toInstant()
    private val zones = listOf(ZoneRevision(ZoneOffset.UTC, 1, midnight))

    @Test fun delayedAssessmentIsNotRetroactive() {
        val goals = listOf(
            CertifiedGoal("first", 1, date, true, midnight.plusSeconds(5), date),
            CertifiedGoal("late", 2, date, true, midnight.plusSeconds(90000), date.plusDays(1)),
            CertifiedGoal("none", 3, date.plusDays(3), false, midnight.plusSeconds(90001), date.plusDays(1)),
        )
        val result = GoalPolicy.week(zones, goals, date)
        assertEquals(listOf("first","first","late","none","none","none","none"),
            (0L..6L).map { result.getValue(date.plusDays(it)).goal })
    }

    @Test fun aStopWithdrawsEvenAlreadyScheduledTargetsAndDoesNotRegradeYesterday() {
        val goals = listOf(
            CertifiedGoal("active", 1, date, true, midnight, date),
            CertifiedGoal("scheduled", 2, date.plusDays(2), true, midnight.plusSeconds(10), date),
            CertifiedGoal("paused", 3, date.plusDays(1), false, midnight.plusSeconds(90000), date.plusDays(1)),
            CertifiedGoal("resumed", 4, date.plusDays(3), true, midnight.plusSeconds(180000), date.plusDays(2)),
        )
        val result = GoalPolicy.week(zones, goals, date)
        assertEquals(listOf("active", "paused", "paused", "resumed"),
            (0L..3L).map { result.getValue(date.plusDays(it)).goal })
    }

    @Test fun remembersSkippedDateAfterTravel() {
        val west = ZoneRevision(ZoneId.of("Etc/GMT+12"), 1, midnight.plusSeconds(43200))
        val east = ZoneRevision(ZoneId.of("Pacific/Kiritimati"), 2, west.at.plusSeconds(3600))
        val result = GoalPolicy.week<String>(listOf(west, east), emptyList(), date)
        assertEquals(true, result.getValue(date.plusDays(1)).skipped)
        assertEquals(false, result.getValue(date.plusDays(2)).skipped)
        val day = requireNotNull(CalendarPolicy.current(listOf(west, east), east.at))
        assertTrue(day.deadline(date.plusDays(1)) >= day.closesAt)
    }
}
