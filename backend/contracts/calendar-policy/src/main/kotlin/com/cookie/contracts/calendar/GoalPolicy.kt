package com.cookie.contracts.calendar

import java.time.*

data class CertifiedGoal<T>(
    val value: T, val revision: Long, val effectiveFrom: LocalDate, val calculated: Boolean,
    val committedAt: Instant, val profileDateAtCommit: LocalDate?,
)

data class ProjectedDate<T>(val goal: T?, val skipped: Boolean)

object GoalPolicy {
    /** Ordered commit history. Only the first applicable calculated goal may arrive during an open day. */
    fun <T> choose(
        goals: List<CertifiedGoal<T>>, date: LocalDate, opened: Instant, before: Instant, hadGoal: Boolean,
    ): CertifiedGoal<T>? {
        val atOpen = goals.asSequence().filter {
            it.committedAt < before && it.committedAt <= opened && it.effectiveFrom <= date
        }.maxByOrNull { it.revision }
        // Health can withdraw a recommendation during the day. The highest
        // applicable stop also supersedes any lower, future-dated revision.
        val stop = goals.asSequence().filter {
            !it.calculated && it.committedAt < before &&
                (it.effectiveFrom <= date || it.profileDateAtCommit?.let { local -> it.effectiveFrom <= local } == true)
        }.maxByOrNull { it.revision }
        val selected = if (hadGoal || atOpen?.calculated == true) atOpen else goals.firstOrNull {
            it.calculated && it.committedAt >= opened && it.committedAt < before &&
                (it.effectiveFrom <= date || it.profileDateAtCommit?.let { local -> it.effectiveFrom <= local } == true)
        } ?: atOpen
        return if (stop != null && (selected == null || stop.revision > selected.revision)) stop else selected
    }

    /** Reconstruct the same openings as Progress. Jump over constant-zone spans without new decisions. */
    fun <T> week(
        profiles: List<ZoneRevision>, goals: List<CertifiedGoal<T>>, start: LocalDate,
    ): Map<LocalDate, ProjectedDate<T>> {
        val result = mutableMapOf<LocalDate, ProjectedDate<T>>()
        val end = start.plusDays(6)
        var profile = profiles.first()
        var opened = profile.at
        var date = opened.atZone(profile.zone).toLocalDate()
        var applied = false
        var index = 1
        while (date <= end) {
            val close = date.plusDays(1).atStartOfDay(profile.zone).toInstant()
            val goal = choose(goals, date, opened, close, applied)
            if (goal?.calculated == true) applied = true
            if (date >= start) result[date] = ProjectedDate(goal?.value, false)
            if (date == end) break
            if (date < start) {
                val nextProfile = profiles.getOrNull(index)?.at?.minusNanos(1)?.atZone(profile.zone)?.toLocalDate()
                val nextDecision = if (applied) null else goals.asSequence().filter { it.calculated }
                    .map { maxOf(it.committedAt.atZone(profile.zone).toLocalDate(), it.effectiveFrom) }
                    .filter { it > date }.minOrNull()
                val jump = minOf(start, nextProfile ?: start, nextDecision ?: start)
                if (jump > date.plusDays(1)) {
                    // Stop on the day before a zone change, including skipped civil dates at the date line.
                    val beforeJump = jump.minusDays(1).atStartOfDay(profile.zone)
                    if (beforeJump.toLocalDate() < jump) {
                        date = beforeJump.toLocalDate()
                        opened = beforeJump.toInstant()
                        continue
                    }
                }
            }
            while (index < profiles.size && profiles[index].at <= close) profile = profiles[index++]
            val next = requireNotNull(CalendarPolicy.nextOpening(date, close, profile,
                profiles.subList(index, profiles.size), Instant.MAX))
            profile = next.first
            opened = next.second
            val nextDate = opened.atZone(profile.zone).toLocalDate()
            for (missing in date.plusDays(1).datesUntil(nextDate)) {
                if (missing in start..end) result[missing] = ProjectedDate(null, true)
            }
            date = nextDate
            while (index < profiles.size && profiles[index].at <= opened) index++
        }
        return result
    }
}
