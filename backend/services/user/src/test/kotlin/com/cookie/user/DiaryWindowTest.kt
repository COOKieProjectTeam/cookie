package com.cookie.user

import com.cookie.contracts.calendar.*
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.*

class DiaryWindowTest {
    private fun zone(id: String, at: String, seq: Long) = ZoneRevision(ZoneId.of(id),seq,Instant.parse(at))
    private fun window(now: String, vararg history: ZoneRevision) =
        requireNotNull(CalendarPolicy.diaryWindow(history.toList(),Instant.parse(now)))

    @Test fun skippedAndEmptyDays() {
        val west = zone("Pacific/Pago_Pago","2026-03-12T12:00:00Z",1)
        val east = zone("Pacific/Kiritimati","2026-03-14T20:00:00Z",2)
        fun days(now: String) = window(now,west,east).days.map { it.date.dayOfMonth }
        assertThat(days("2026-03-15T10:59:59Z")).containsExactly(13,14)
        assertThat(days("2026-03-15T11:00:00Z")).containsExactly(14,16)
        assertThat(days("2026-03-16T10:00:00Z")).containsExactly(16,17)
    }

    @Test fun repeatedDateDoesNotReopen() {
        val east = zone("Pacific/Kiritimati","2026-03-12T12:00:00Z",1)
        val west = zone("Pacific/Pago_Pago","2026-03-14T05:00:00Z",2)
        val gap = window("2026-03-15T10:59:59Z",east,west)
        assertThat(gap.awaitingOpening).isTrue()
        assertThat(gap.days.map { it.date.dayOfMonth }).containsExactly(13,14)
        assertThat(gap.refreshAt).isEqualTo(Instant.parse("2026-03-15T11:00:00Z"))
        val next = window("2026-03-15T11:00:00Z",east,west)
        assertThat(next.days.map { it.date.dayOfMonth }).containsExactly(14,15)
        assertThat(next.days.first().zone).isEqualTo(east.zone)
    }

    @Test fun firstDayAndDst() {
        val berlin = zone("Europe/Berlin","2026-03-29T01:15:00Z",1)
        val first = window("2026-03-29T20:00:00Z",berlin)
        assertThat(first.days.single().openedAt).isEqualTo(berlin.at)
        assertThat(first.refreshAt).isEqualTo(Instant.parse("2026-03-29T22:00:00Z"))
        val autumn = window("2026-10-25T02:00:00Z",berlin)
        assertThat(Duration.between(autumn.days.last().openedAt,autumn.refreshAt)).isEqualTo(Duration.ofHours(25))
    }
}
