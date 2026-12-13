package com.cookie.meal_planner.domain

import org.junit.jupiter.api.Test
import java.time.*

class PlanningCalendarTest {
    @Test fun scheduleAndRecovery() {
        val zone = ZoneId.of("Europe/Moscow")
        val activation = Instant.parse("2026-12-13T10:00:00Z")
        val first = PlanningCalendar.initial(activation,zone)
        check(first == LocalDate.parse("2026-12-14"))
        val fifth = Instant.parse("2026-12-18T07:00:00Z")
        check(PlanningCalendar.next(first,zone) == fifth)
        check(PlanningCalendar.due(fifth.minusNanos(1),zone,activation,first,first.plusDays(4))==null)
        val second = PlanningCalendar.due(fifth,zone,activation,first,first.plusDays(4))!!
        check(!second.newCycle && second.start==first.plusWeeks(1))
        val missed = PlanningCalendar.due(fifth.plusSeconds(86400*3),zone,activation,first,second.start)!!
        check(missed.newCycle && missed.start==second.start.plusDays(1) && missed.index==0)
        val reminder = Instant.parse("2026-12-20T15:00:00Z")
        check(PlanningCalendar.reminder(second.start,zone,reminder.minusSeconds(7200))==reminder)
        check(PlanningCalendar.reminder(second.start,zone,reminder.minusSeconds(7199))==null)
        val berlin = ZoneId.of("Europe/Berlin")
        check(PlanningCalendar.at(LocalDate.parse("2026-10-25"),2,berlin)==Instant.parse("2026-10-25T00:00:00Z"))
        check(PlanningCalendar.at(LocalDate.parse("2026-03-29"),2,berlin)==Instant.parse("2026-03-29T01:00:00Z"))
    }
}
