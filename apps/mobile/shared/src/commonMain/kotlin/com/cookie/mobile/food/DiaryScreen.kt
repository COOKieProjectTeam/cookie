package com.cookie.mobile.food

import com.cookie.mobile.generated.model.DiaryDay
import kotlinx.datetime.LocalDate
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource

data class DiaryMoment(val date: LocalDate, val eatenAt: Instant)

/** Reload on resume, profile change, or expiry. The device's zone is display-only.
 * Use dateFor for new selections. Re-send an existing command unchanged on retry. */
class DiaryScreen internal constructor(
    val day: DiaryDay,
    private val requestStarted: TimeMark,
    private val received: TimeMark = TimeSource.Monotonic.markNow(),
) {
    private val window get() = day.foodEditing?.takeIf {
        it.serverNow + requestStarted.elapsedNow() < it.refreshAt
    }
    val needsRefresh get() = window == null
    val editableDates get() = window?.days.orEmpty().map { it.localDate }
    val editable get() = window?.editable == true && day.date in editableDates

    val editingHint: String get() {
        val dates = editableDates
        if (dates.isEmpty()) return FoodProblem.CALENDAR_UNAVAILABLE.text
        val prefix = if (editable) "" else "Этот день доступен только для просмотра. "
        return prefix + "Можно изменить записи за " + dates.joinToString(" и ") + "."
    }

    /** Use this pair for "now" even when the device clock runs ahead.
     * Starting at receipt conservatively excludes response transit time. */
    fun nowSelection(): DiaryMoment? {
        val at = (window ?: return null).serverNow + received.elapsedNow()
        return DiaryMoment(dateFor(at) ?: return null, at)
    }

    /** A repeated wall-clock date need not be the diary day. */
    fun dateFor(eatenAt: Instant): LocalDate? {
        val current = window ?: return null
        if (eatenAt > current.serverNow + received.elapsedNow()) return null
        return current.days.lastOrNull { it.openedAt <= eatenAt }?.localDate
    }
}
