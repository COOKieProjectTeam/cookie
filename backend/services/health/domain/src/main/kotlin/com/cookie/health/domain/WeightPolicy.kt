package com.cookie.health.domain

import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

data class WeightReading(
    val kg: BigDecimal,
    val at: Instant,
    val localDate: LocalDate,
    val confirmed: Boolean = false,
    val unintentionalLoss: Boolean? = null,
)

enum class WeightReview { ACTIVE, VERIFY, PAUSE, MAINTENANCE, RECALCULATE }

object WeightPolicy {
    fun suspect(previous: WeightReading?, current: WeightReading): Boolean {
        if (previous == null || current.confirmed) return false
        return Duration.between(previous.at, current.at).abs() <= Duration.ofHours(24) &&
            (current.kg - previous.kg).abs() > previous.kg * "0.03".toBigDecimal()
    }

    /** Rebuild from non-deleted facts on every correction, import and removal. Never prescribe a new goal. */
    fun review(accepted: AssessmentInputs, date: LocalDate, measurements: List<WeightReading>): WeightReview {
        if (date < accepted.birthDate.plusYears(14) || measurements.isEmpty()) return WeightReview.PAUSE
        val size = BodySize(accepted.sex, accepted.birthDate, date, accepted.heightCm)
        val readings = measurements.sortedBy { it.at }
        val current = readings.last()
        val previous = mutableListOf<WeightReading>()
        for (reading in readings.dropLast(1)) {
            if (!suspect(previous.lastOrNull(), reading) && (reading.confirmed || size.inSurveyRange(reading.kg))) {
                previous += reading
            }
        }
        if (suspect(previous.lastOrNull(), current) || !current.confirmed && !size.inSurveyRange(current.kg)) {
            return WeightReview.VERIFY
        }
        if (!size.supportsCurrent(current.kg)) return WeightReview.PAUSE

        val direction = accepted.weeklyChangeKg.signum()
        if (direction < 0 && date >= accepted.birthDate.plusYears(20)) {
            val threshold = if (size.below(current.kg, 20.toBigDecimal())) "0.95" else "0.90"
            val window = current.localDate.minusMonths(6)..current.localDate.minusMonths(3)
            if (previous.any { it.localDate in window && current.kg < it.kg * threshold.toBigDecimal() }) {
                when (current.unintentionalLoss) {
                    null -> return WeightReview.VERIFY
                    true -> return WeightReview.PAUSE
                    false -> Unit
                }
            }
        }

        val target = accepted.targetWeightKg
        if (direction != 0 && target != null) {
            fun reached(reading: WeightReading) = if (direction < 0) reading.kg <= target else reading.kg >= target
            if (reached(current)) {
                val window = current.localDate.minusDays(7)..current.localDate.minusDays(1)
                val repeated = previous.any { it.localDate in window && reached(it) && size.supportsCurrent(it.kg) }
                return if (current.confirmed || repeated) WeightReview.MAINTENANCE else WeightReview.PAUSE
            }
        }
        val revised = accepted.copy(
            currentWeightKg = current.kg,
            targetWeightKg = target.takeIf { direction != 0 },
        )
        try {
            if (AssessmentPolicy.assess(revised, date).outcome != AssessmentOutcome.CALCULATED) return WeightReview.PAUSE
        } catch (_: InvalidAssessment) {
            return WeightReview.PAUSE
        }
        if ((current.kg - accepted.currentWeightKg).abs() >= accepted.currentWeightKg * "0.05".toBigDecimal()) {
            return WeightReview.RECALCULATE
        }
        return WeightReview.ACTIVE
    }
}
