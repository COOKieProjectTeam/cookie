package com.cookie.progress

import com.cookie.contracts.calendar.CalendarPolicy
import com.cookie.contracts.calendar.ZoneRevision
import java.time.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class CalendarPolicyCompatibilityTest {
    private val first = Instant.parse("2026-12-10T01:00:00Z")
    private val base = ZoneRevision(ZoneOffset.UTC, 1, first)
    private val west = ZoneRevision(ZoneId.of("America/Los_Angeles"), 2, first.plusSeconds(60))

    @Test fun pinnedCloseAndRepeatedDate() {
        val history = listOf(base, west)
        val day = CalendarPolicy.current(history, first.plusSeconds(120))!!
        assertEquals(Instant.parse("2026-12-11T00:00:00Z"), day.closesAt)
        val wait = CalendarPolicy.current(history, day.closesAt)!!
        assertTrue(wait.awaitingOpening)
        assertEquals(day.date.plusDays(1), wait.date)
        assertEquals(Instant.parse("2026-12-12T08:00:00Z"), wait.closesAt)
        assertEquals(wait.closesAt, day.deadline(wait.date))
        assertFalse(CalendarPolicy.current(history, day.closesAt.plusSeconds(28800))!!.awaitingOpening)
    }

    @Test fun eastwardChangeDoesNotBackdateDayOpening() {
        val east=ZoneRevision(ZoneId.of("Asia/Yekaterinburg"),2,Instant.parse("2026-12-10T21:00:00Z"))
        val history=listOf(base,east)
        val before=CalendarPolicy.current(history,east.at)!!
        val after=CalendarPolicy.current(history,before.closesAt.plusSeconds(60))!!
        assertEquals(before.closesAt,after.openedAt)
        assertTrue(after.openedAt>after.date.atStartOfDay(east.zone).toInstant())
        assertEquals(Instant.parse("2026-12-11T19:00:00Z"),after.closesAt)
        assertEquals(after.closesAt, CalendarPolicy.current(history,after.closesAt)!!.openedAt)
    }

    @Test fun dstAndSkippedDate() {
        val zone = ZoneId.of("Europe/Berlin")
        for ((date,hours) in listOf("2026-03-29" to 23L, "2026-10-25" to 25L)) {
            val start = LocalDate.parse(date).atStartOfDay(zone).toInstant()
            val open = CalendarPolicy.current(listOf(ZoneRevision(zone, 1, start)), start)!!
            assertEquals(hours, Duration.between(start, open.closesAt).toHours())
        }
        val at = Instant.parse("2026-12-10T12:00:00Z")
        val history = listOf(ZoneRevision(ZoneId.of("Pacific/Honolulu"), 1, at),
            ZoneRevision(ZoneId.of("Pacific/Kiritimati"), 2, at.plusSeconds(1)))
        assertEquals(LocalDate.parse("2026-12-12"), CalendarPolicy.current(history, Instant.parse("2026-12-11T10:00:00Z"))!!.date)
    }
}
