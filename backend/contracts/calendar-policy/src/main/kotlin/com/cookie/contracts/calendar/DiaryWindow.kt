package com.cookie.contracts.calendar

import java.time.Instant

data class DiaryWindow(val days: List<OpenDay>, val refreshAt: Instant, val awaitingOpening: Boolean)

/** A pending opening is a prediction, never an editable date. Look behind the
 * last actual opening, including when a westward move postponed that opening. */
fun CalendarPolicy.diaryWindow(history: List<ZoneRevision>, now: Instant): DiaryWindow? {
    fun actual(day: OpenDay): OpenDay {
        if (!day.awaitingOpening) return day
        // The previous day closed at midnight in its own frozen zone. Ask
        // current() to certify the boundary, even across a skipped midnight.
        val ends = history.asSequence().map { it.zone }.distinct()
            .map { day.date.atStartOfDay(it).toInstant() }.distinct()
        return ends.mapNotNull { end ->
            current(history, end.minusNanos(1))?.takeIf {
                !it.awaitingOpening && it.date.plusDays(1) == day.date && it.closesAt == end
            }
        }.first()
    }
    val observed = current(history, now) ?: return null
    val latest = actual(observed)
    val previous = current(history, latest.openedAt.minusNanos(1))?.let(::actual)
    val refresh = if (observed.awaitingOpening) observed.date.atStartOfDay(observed.zone).toInstant()
        else latest.closesAt
    check(refresh > now)
    return DiaryWindow(listOfNotNull(previous, latest), refresh, observed.awaitingOpening)
}
