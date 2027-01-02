package com.cookie.contracts.calendar

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** An already opened day keeps its boundary even after a timezone change. */
data class ZoneRevision(val zone: ZoneId, val seq: Long, val at: Instant)
data class SkippedDate(val date: LocalDate, val previousSeq: Long, val nextSeq: Long, val nextOpenedAt: Instant)
data class OpenDay(
    val date: LocalDate, val zone: ZoneId, val closesAt: Instant, val nextZone: ZoneId = zone,
    val awaitingOpening: Boolean = false,
    val openedAt: Instant = date.atStartOfDay(zone).toInstant(),
) {
    // The account lock serializes changes to nextZone until this transaction commits.
    fun deadline(firstAffected: LocalDate): Instant {
        require(firstAffected >= date)
        return if (firstAffected == date) closesAt else maxOf(closesAt, firstAffected.plusDays(1).atStartOfDay(nextZone).toInstant())
    }
}

object CalendarPolicy {
    fun applies(committedAt: Instant, validBefore: Instant) = committedAt < validBefore

    fun nextOpening(
        previous: LocalDate, closedAt: Instant, initial: ZoneRevision,
        revisions: List<ZoneRevision>, through: Instant,
    ): Pair<ZoneRevision, Instant>? {
        var at = closedAt
        var profile = initial
        for (next in revisions) {
            if (next.at <= closedAt) continue
            if (next.at > through) break
            val candidate = maxOf(at, previous.plusDays(1).atStartOfDay(profile.zone).toInstant())
            if (candidate < next.at) return profile to candidate
            profile = next
            at = next.at
        }
        val start = maxOf(at, previous.plusDays(1).atStartOfDay(profile.zone).toInstant())
        return if (start <= through) profile to start else null
    }

    /** Input is the ordered, commit-certified profile history, one final value per transaction. */
    fun current(revisions: List<ZoneRevision>, now: Instant, onSkipped: (SkippedDate) -> Unit = {}): OpenDay? {
        var profile = revisions.firstOrNull() ?: return null
        val latest = revisions.lastOrNull { it.at <= now } ?: return null
        if (profile.at > now) return null
        var date = profile.at.atZone(profile.zone).toLocalDate()
        var openedAt = profile.at
        var index = 1
        while (true) {
            val close = date.plusDays(1).atStartOfDay(profile.zone).toInstant()
            if (now < close) return OpenDay(date, profile.zone, close, latest.zone, openedAt=openedAt)
            // Skip long spans in a constant timezone. A change at midnight belongs to the opening.
            val next = revisions.getOrNull(index)
            if (next == null || next.at > now) {
                val today = now.atZone(profile.zone).toLocalDate()
                return OpenDay(today, profile.zone, today.plusDays(1).atStartOfDay(profile.zone).toInstant())
            }
            if (next.at > close) {
                date = next.at.minusNanos(1).atZone(profile.zone).toLocalDate()
                openedAt = date.atStartOfDay(profile.zone).toInstant()
                continue
            }
            val previous = profile
            while (index < revisions.size && revisions[index].at <= close) profile = revisions[index++]
            val (effective, opened) = nextOpening(date, close, profile, revisions.subList(index, revisions.size), now)
                ?: return OpenDay(date.plusDays(1), latest.zone,
                    date.plusDays(2).atStartOfDay(latest.zone).toInstant(), awaitingOpening = true)
            profile = effective
            openedAt = opened
            val nextDate = opened.atZone(profile.zone).toLocalDate()
            // Emit only after an actual opening. A predicted skip can still be cancelled by a later zone change.
            for (missing in date.plusDays(1).datesUntil(nextDate)) {
                onSkipped(SkippedDate(missing, previous.seq, profile.seq, opened))
            }
            date = nextDate
            while (index < revisions.size && revisions[index].at <= opened) index++
        }
    }
}
