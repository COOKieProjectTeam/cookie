package com.cookie.health.domain

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WeightPolicyTest {
    private val date = LocalDate.of(2026, 9, 15)
    private val now = date.atStartOfDay(ZoneOffset.UTC).toInstant()
    private val accepted = AssessmentInputs(
        AssessmentSex.MALE, date.minusYears(30), 180.toBigDecimal(), 80.toBigDecimal(),
        75.toBigDecimal(), "-0.25".toBigDecimal(), AssessmentActivity.INACTIVE, MacroProfile.BALANCED, true,
    )

    private fun reading(kg: String, at: Instant = now) =
        WeightReading(kg.toBigDecimal(), at, at.atZone(ZoneOffset.UTC).toLocalDate())

    private fun evaluate(vararg facts: WeightReading, input: AssessmentInputs = accepted) =
        WeightPolicy.review(input, date, facts.toList())

    @Test
    fun jumpsRequireConfirmationWithin24Hours() {
        val yesterday = reading("80", now.minusSeconds(86400))
        assertFalse(WeightPolicy.suspect(yesterday, reading("77.60")))
        assertTrue(WeightPolicy.suspect(yesterday, reading("82.41")))
        assertFalse(WeightPolicy.suspect(yesterday, reading("82.41", now.plusSeconds(1))))
        val typo = reading("8")
        assertEquals(WeightReview.VERIFY, evaluate(yesterday, typo))
        assertEquals(WeightReview.PAUSE, evaluate(yesterday, typo.copy(confirmed = true)))
        assertEquals(WeightReview.VERIFY, evaluate(typo))
        assertEquals(WeightReview.ACTIVE, evaluate(yesterday, typo, reading("79.90", now.plusSeconds(1))))
    }

    @Test
    fun firstCrossingPausesAndRepeatOrExplicitConfirmationOffersMaintenance() {
        val first = reading("74.9")
        assertEquals(WeightReview.PAUSE, evaluate(first))
        assertEquals(WeightReview.PAUSE, evaluate(first, reading("75", now.plusSeconds(3600))))
        assertEquals(WeightReview.MAINTENANCE, evaluate(first.copy(confirmed = true)))
        val weekAgo = reading("75", now.minusSeconds(7 * 86400))
        assertEquals(WeightReview.MAINTENANCE, evaluate(first, weekAgo))
        assertEquals(WeightReview.PAUSE, evaluate(first, reading("75", now.minusSeconds(8 * 86400))))
        assertEquals(WeightReview.PAUSE, evaluate(reading("40").copy(confirmed = true)))
        val gain = accepted.copy(currentWeightKg = 70.toBigDecimal(), weeklyChangeKg = "0.25".toBigDecimal())
        assertEquals(WeightReview.PAUSE, evaluate(reading("75"), input = gain))
        assertEquals(WeightReview.MAINTENANCE, evaluate(reading("75.01").copy(confirmed = true), input = gain))
    }

    @Test
    fun correctionsAndRemovalsRebuildFromMeasurementTime() {
        val latest = reading("80")
        val historical = reading("75", now.minusSeconds(5 * 86400))
        assertEquals(WeightReview.ACTIVE, evaluate(latest, historical))
        assertEquals(WeightReview.PAUSE, evaluate(historical))
        assertEquals(WeightReview.PAUSE, evaluate())
        assertEquals(WeightReview.RECALCULATE, evaluate(reading("76")))
        assertEquals(WeightReview.ACTIVE, evaluate(reading("76.01")))
        val nearBoundary = accepted.copy(currentWeightKg = 60.toBigDecimal(), weeklyChangeKg = 0.toBigDecimal(), targetWeightKg = null)
        assertEquals(WeightReview.PAUSE, evaluate(reading("59.93"), input = nearBoundary))
    }

    @Test
    fun potentialUnintentionalLossIsNotAchievement() {
        val sixMonths = reading("90", date.minusMonths(6).atStartOfDay(ZoneOffset.UTC).toInstant())
        val latest = reading("75").copy(confirmed = true)
        assertEquals(WeightReview.VERIFY, evaluate(sixMonths, latest))
        assertEquals(WeightReview.PAUSE, evaluate(sixMonths, latest.copy(unintentionalLoss = true)))
        assertEquals(WeightReview.MAINTENANCE, evaluate(sixMonths, latest.copy(unintentionalLoss = false)))
        assertEquals(WeightReview.MAINTENANCE, evaluate(sixMonths.copy(localDate = sixMonths.localDate.minusDays(1)), latest))
        assertEquals(WeightReview.VERIFY, evaluate(sixMonths.copy(kg = 68.toBigDecimal()), reading("64")))
    }
}
