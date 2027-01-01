package com.cookie.health.domain

import java.time.LocalDate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class UnsafeGoalTest {
    @ParameterizedTest
    @ValueSource(ints = [40, 1, 800])
    fun unsafeTargetNeverProducesRecommendation(target: Int) {
        val input = AssessmentInputs(
            AssessmentSex.MALE, LocalDate.of(1996, 1, 1), 180.toBigDecimal(), 85.toBigDecimal(),
            target.toBigDecimal(), (if (target > 85) "0.25" else "-0.25").toBigDecimal(),
            AssessmentActivity.INACTIVE, MacroProfile.BALANCED, true,
        )
        val result = try {
            AssessmentPolicy.assess(input, LocalDate.of(2026, 1, 1))
        } catch (e: InvalidAssessment) {
            assertEquals("targetWeightKg", e.field)
            return
        }
        assertEquals(AssessmentOutcome.NO_CALORIE_GOAL, result.outcome)
        assertEquals(null, result.calories)
    }
}
