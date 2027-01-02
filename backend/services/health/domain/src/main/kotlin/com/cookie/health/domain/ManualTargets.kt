package com.cookie.health.domain

import java.math.BigDecimal

/**
 * Personal references only. The 4/9/4 consistency check is for goals entered together,
 * never a replacement for the energy reported for a food or an achievement tolerance.
 */
data class ManualTargets(
    val calories: NutritionTarget,
    val proteinG: NutritionTarget,
    val fatG: NutritionTarget,
    val carbsG: NutritionTarget,
) {
    internal fun validate() {
        calories.validateShape("calories", whole = true)
        proteinG.validateShape("proteinG")
        fatG.validateShape("fatG")
        carbsG.validateShape("carbsG")
        if (calories.kind != TargetKind.POINT && calories.kind != TargetKind.RANGE) {
            throw InvalidAssessment("calories")
        }
        val macros = listOf(proteinG to 4, fatG to 9, carbsG to 4)
        val fractional = macros.any { (band, _) -> band.values.any { it.stripTrailingZeros().scale() > 0 } }
        // Half a unit on calories plus half a gram step on each macro.
        val tolerance = if (fractional) "1.35".toBigDecimal() else 9.toBigDecimal()
        val minimum = macros.sumOf { (band, factor) -> (band.minimum ?: BigDecimal.ZERO) * factor.toBigDecimal() }
        val maximum = if (macros.any { it.first.maximum == null }) null else
            macros.sumOf { (band, factor) -> checkNotNull(band.maximum) * factor.toBigDecimal() }
        if (minimum > checkNotNull(calories.maximum) + tolerance ||
            maximum != null && maximum + tolerance < checkNotNull(calories.minimum)) {
            throw InvalidAssessment("calories")
        }
    }

    internal fun assess(eer: BigDecimal, direction: Int): Assessment {
        val low = checkNotNull(calories.minimum)
        val high = checkNotNull(calories.maximum)
        if (low < 1500.toBigDecimal()) {
            return Assessment(AssessmentOutcome.NO_CALORIE_GOAL, AssessmentReason.BELOW_CALORIE_FLOOR)
        }
        if (direction < 0 && high >= eer || direction > 0 && low <= eer) throw InvalidAssessment("calories")
        return Assessment(
            AssessmentOutcome.CALCULATED, null, calories, proteinG, fatG, carbsG,
            eerKcal = eer, personalOnly = true,
        )
    }

    private val NutritionTarget.values get() = listOfNotNull(low, center, high)
    private val NutritionTarget.minimum get() = if (kind == TargetKind.POINT) center else low
    private val NutritionTarget.maximum get() = if (kind == TargetKind.POINT) center else high

    private fun NutritionTarget.validateShape(field: String, whole: Boolean = false) {
        val valid = when (kind) {
            TargetKind.POINT -> low == null && center != null && high == null
            TargetKind.RANGE -> low != null && high != null && low < high && (center == null || center in low..high)
            TargetKind.UPPER_LIMIT -> low == null && center == null && high != null
            TargetKind.AT_LEAST -> low != null && center == null && high == null
        }
        val decimals = if (whole) 0 else 1
        if (!valid || values.any {
                it.signum() <= 0 || it > Int.MAX_VALUE.toBigDecimal() || it.stripTrailingZeros().scale() > decimals
            }) throw InvalidAssessment(field)
    }
}
