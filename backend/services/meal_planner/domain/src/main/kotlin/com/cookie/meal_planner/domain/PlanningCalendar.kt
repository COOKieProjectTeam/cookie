package com.cookie.meal_planner.domain

import java.time.*

object PlanningCalendar {
    fun initial(activation: Instant, zone: ZoneId) = activation.atZone(zone).toLocalDate().plusDays(1)
    fun at(date: LocalDate, hour: Int, zone: ZoneId): Instant {
        val local = date.atTime(hour,0)
        val offsets = zone.rules.getValidOffsets(local)
        return offsets.firstOrNull()?.let { local.toInstant(it) } ?: zone.rules.getTransition(local).instant
    }
    fun next(start: LocalDate, zone: ZoneId) = at(start.plusDays(4),10,zone)
    fun reminder(start: LocalDate, zone: ZoneId, ready: Instant): Instant? =
        at(start.minusDays(1),18,zone).takeIf { !ready.isAfter(it.minusSeconds(7200)) }

    data class Window(val start: LocalDate,val index: Int,val kind: String,val newCycle: Boolean)
    fun due(now: Instant, zone: ZoneId, activation: Instant, lastWeek: LocalDate?, today: LocalDate): Window? {
        val start = lastWeek?.plusDays(7) ?: initial(activation,zone)
        if (start<=today) return Window(today.plusDays(1),0,"RECOVERY",true)
        if (lastWeek==null) return Window(start,0,"INITIAL",true)
        if (now<next(lastWeek,zone)) return null
        return Window(start,1,"NEXT_WEEK",false)
    }
}
