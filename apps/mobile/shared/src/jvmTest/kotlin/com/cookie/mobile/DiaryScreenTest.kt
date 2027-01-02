package com.cookie.mobile

import com.cookie.mobile.food.DiaryScreen
import com.cookie.mobile.generated.model.DiaryDay
import com.cookie.mobile.generated.model.DiaryFoodEditing
import com.cookie.mobile.generated.model.DiaryFoodOpening
import com.cookie.mobile.generated.model.Nutrition
import kotlinx.datetime.LocalDate
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource

class DiaryScreenTest {
    private val now = Instant.parse("2026-03-29T21:59:58Z")
    private val date = LocalDate.parse("2026-03-29")
    private val opening = DiaryFoodOpening(date, Instant.parse("2026-03-28T23:00:00Z"), "Europe/Berlin")
    private val day = DiaryDay(date, emptyList(), Nutrition("0", null, null, null, null),
        DiaryFoodEditing(true, now, now + 2.seconds, false, listOf(opening)))

    @Test fun expiresAtPinnedMidnightEvenIfResponseWasDelayed() {
        val clock = TestTimeSource()
        val sent = clock.markNow()
        clock += 1.seconds
        val screen = DiaryScreen(day, sent, clock.markNow())
        assertTrue(screen.editable)
        val current = assertNotNull(screen.nowSelection())
        assertEquals(date, current.date)
        assertEquals(now, current.eatenAt)
        assertEquals(date, screen.dateFor(now))
        assertNull(screen.dateFor(now + 1.seconds))
        assertNull(screen.dateFor(opening.openedAt - 1.seconds))
        clock += 1.seconds
        assertTrue(screen.needsRefresh)
        assertFalse(screen.editable)
        assertTrue(screen.editableDates.isEmpty())
        assertNull(screen.dateFor(now))
        assertNull(screen.nowSelection())
    }

    @Test fun missingEditingMetadataKeepsHistoryReadOnly() {
        val screen = DiaryScreen(day.copy(foodEditing = null), TestTimeSource().markNow())
        assertFalse(screen.editable)
        assertTrue(screen.editingHint.contains("только для просмотра"))
    }
}
