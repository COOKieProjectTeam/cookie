package com.cookie.health.domain

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.LocalDate

enum class AssessmentSex { MALE, FEMALE }
enum class AssessmentActivity { INACTIVE, LOW_ACTIVE, ACTIVE, VERY_ACTIVE }
enum class MacroProfile { BALANCED, HIGH_PROTEIN, LOW_CARB, KETO }
enum class AssessmentOutcome { CALCULATED, NO_CALORIE_GOAL, MAINTENANCE_PREVIEW_AVAILABLE }
enum class AssessmentReason { OUTSIDE_POLICY_SCOPE, BELOW_CALORIE_FLOOR }
enum class TargetKind { RANGE, UPPER_LIMIT, AT_LEAST, POINT }

data class NutritionTarget(val kind: TargetKind, val low: BigDecimal?, val center: BigDecimal?, val high: BigDecimal?)
data class Assessment(
    val outcome: AssessmentOutcome,
    val reason: AssessmentReason?,
    val calories: NutritionTarget? = null,
    val proteinG: NutritionTarget? = null,
    val fatG: NutritionTarget? = null,
    val carbsG: NutritionTarget? = null,
    val fiberG: NutritionTarget? = null,
    val waterMl: Int? = null,
    val eerKcal: BigDecimal? = null,
    val personalOnly: Boolean = false,
)

data class AssessmentInputs(
    val sex: AssessmentSex,
    val birthDate: LocalDate,
    val heightCm: BigDecimal,
    val currentWeightKg: BigDecimal,
    val targetWeightKg: BigDecimal?,
    val weeklyChangeKg: BigDecimal,
    val activity: AssessmentActivity,
    val macroProfile: MacroProfile,
    val standardAdultPolicyApplies: Boolean,
    val manual: ManualTargets? = null,
    val waterMl: Int? = null,
    val unintentionalLoss: Boolean = false,
)

class InvalidAssessment(val field: String) : RuntimeException("INVALID_ASSESSMENT")

object AssessmentPolicy {
    const val VERSION = "eer2023-balanced-v2"

    private class Equation(a: String, b: String, c: String, d: String) {
        private val intercept = a.toBigDecimal()
        private val age = b.toBigDecimal()
        private val height = c.toBigDecimal()
        private val weight = d.toBigDecimal()

        fun calculate(years: Int, heightCm: BigDecimal, weightKg: BigDecimal) =
            intercept + age * years.toBigDecimal() + height * heightCm + weight * weightKg
    }

    private val male = listOf(
        Equation("753.07", "-10.83", "6.50", "14.10"),
        Equation("581.47", "-10.83", "8.30", "14.94"),
        Equation("1004.82", "-10.83", "6.52", "15.91"),
        Equation("-517.88", "-10.83", "15.61", "19.11"),
    )
    private val female = listOf(
        Equation("584.90", "-7.01", "5.72", "11.71"),
        Equation("575.77", "-7.01", "6.60", "12.14"),
        Equation("710.25", "-7.01", "6.54", "12.34"),
        Equation("511.83", "-7.01", "9.07", "12.56"),
    )

    private val boys = listOf(
        Equation("-447.51", "3.68", "13.01", "13.15"),
        Equation("19.12", "3.68", "8.62", "20.28"),
        Equation("-388.19", "3.68", "12.66", "20.46"),
        Equation("-671.75", "3.68", "15.38", "23.25"),
    )
    private val girls = listOf(
        Equation("55.59", "-22.25", "8.43", "17.07"),
        Equation("-297.54", "-22.25", "12.77", "14.73"),
        Equation("-189.55", "-22.25", "11.74", "18.34"),
        Equation("-709.59", "-22.25", "18.22", "14.25"),
    )

    fun activityForPal(years: Int, pal: BigDecimal): AssessmentActivity {
        if (years < 14) throw InvalidAssessment("birthDate")
        if (pal < BigDecimal.ONE || pal >= "2.50".toBigDecimal()) throw InvalidAssessment("activity")
        val cuts = if (years < 19) listOf("1.56", "1.73", "1.92") else listOf("1.53", "1.68", "1.85")
        return AssessmentActivity.entries[cuts.count { pal >= it.toBigDecimal() }]
    }

    fun estimate(sex: AssessmentSex, activity: AssessmentActivity, years: Int, heightCm: BigDecimal, weightKg: BigDecimal): BigDecimal {
        if (years < 14) throw InvalidAssessment("birthDate")
        val equations = when (sex) {
            AssessmentSex.MALE -> if (years < 19) boys else male
            AssessmentSex.FEMALE -> if (years < 19) girls else female
        }
        val growth = if (years < 19) 20.toBigDecimal() else BigDecimal.ZERO
        return equations[activity.ordinal].calculate(years, heightCm, weightKg) + growth
    }

    fun assess(input: AssessmentInputs, assessmentDate: LocalDate): Assessment {
        validate(input, assessmentDate)
        val age = completedMonths(input.birthDate, assessmentDate) / 12
        if (age < 14) throw InvalidAssessment("birthDate")
        if (age < 18 && input.manual != null) throw InvalidAssessment("manual")
        val direction = input.weeklyChangeKg.signum()
        if (age < 18 && direction != 0) throw InvalidAssessment("weeklyChangeKg")
        val size = BodySize(input.sex, input.birthDate, assessmentDate, input.heightCm)
        val target = input.targetWeightKg
        if (target != null && !size.inSurveyRange(target)) throw InvalidAssessment("targetWeightKg")
        val unsafeTarget = target != null && (size.underweight(target) || direction > 0 && size.elevated(target))
        // No automatic deficit or surplus based on a young person's present height.
        if (!input.standardAdultPolicyApplies || !size.supportsCurrent(input.currentWeightKg) || unsafeTarget ||
            age < 20 && direction != 0 && input.manual == null || input.unintentionalLoss && direction < 0) {
            return Assessment(AssessmentOutcome.NO_CALORIE_GOAL, AssessmentReason.OUTSIDE_POLICY_SCOPE, waterMl = input.waterMl)
        }
        val eer = estimate(input.sex, input.activity, age, input.heightCm, input.currentWeightKg)
        val result = input.manual?.assess(eer, direction) ?: recommend(eer, input.weeklyChangeKg)
        return result.copy(waterMl = input.waterMl)
    }

    // Four-digit input field in mL. This is not a physiological upper limit or a prescription.
    fun validateWater(waterMl: Int?) {
        if (waterMl != null && waterMl !in 1..9999) throw InvalidAssessment("waterMl")
    }

    private fun validate(input: AssessmentInputs, date: LocalDate) {
        if (input.macroProfile != MacroProfile.BALANCED) throw InvalidAssessment("macroProfile")
        validateWater(input.waterMl)
        input.manual?.validate()
        if (input.birthDate.year !in 1..9999 || input.birthDate > date) throw InvalidAssessment("birthDate")
        if (input.heightCm !in "30".toBigDecimal().."300".toBigDecimal() || input.heightCm.stripTrailingZeros().scale() > 2) {
            throw InvalidAssessment("heightCm")
        }
        if (!validWeight(input.currentWeightKg)) throw InvalidAssessment("currentWeightKg")
        if (input.targetWeightKg != null && !validWeight(input.targetWeightKg)) throw InvalidAssessment("targetWeightKg")
        if (input.weeklyChangeKg.abs().compareTo("0.25".toBigDecimal()) != 0 && input.weeklyChangeKg.signum() != 0) {
            throw InvalidAssessment("weeklyChangeKg")
        }
        val direction = input.targetWeightKg?.compareTo(input.currentWeightKg)
        if ((direction ?: 0) != input.weeklyChangeKg.signum()) throw InvalidAssessment("targetWeightKg")
    }

    fun validWeight(weightKg: BigDecimal): Boolean =
        weightKg.signum() > 0 && weightKg <= "999.99".toBigDecimal() && weightKg.stripTrailingZeros().scale() <= 2

    internal fun recommend(estimate: BigDecimal, weeklyChangeKg: BigDecimal): Assessment {
        val adjustment = weeklyChangeKg * 1100.toBigDecimal()
        val center = (estimate + adjustment).setScale(0, RoundingMode.HALF_UP)
        if (center < 1600.toBigDecimal()) {
            val maintenanceAvailable = weeklyChangeKg.signum() < 0 &&
                estimate.setScale(0, RoundingMode.HALF_UP) >= 1600.toBigDecimal()
            return Assessment(
                if (maintenanceAvailable) AssessmentOutcome.MAINTENANCE_PREVIEW_AVAILABLE else AssessmentOutcome.NO_CALORIE_GOAL,
                AssessmentReason.BELOW_CALORIE_FLOOR,
            )
        }
        val low = center - 100.toBigDecimal()
        val high = center + 100.toBigDecimal()
        val energy = NutritionTarget(TargetKind.RANGE, low, center, high)
        fun range(grams: (BigDecimal) -> BigDecimal): NutritionTarget {
            val (minimum, midpoint, maximum) = listOf(low, center, high).map { grams(it).setScale(2, RoundingMode.HALF_UP) }
            return NutritionTarget(TargetKind.RANGE, minimum, midpoint, maximum)
        }
        val protein = range { it * "0.20".toBigDecimal() / 4.toBigDecimal() }
        val fat = range { (it * "0.30".toBigDecimal()).divide(9.toBigDecimal(), MathContext.DECIMAL128) }
        val carbs = range { it * "0.50".toBigDecimal() / 4.toBigDecimal() }
        val fiber = (center * "0.014".toBigDecimal()).setScale(0, RoundingMode.HALF_UP)
        return Assessment(
            AssessmentOutcome.CALCULATED, null, energy, protein, fat, carbs,
            NutritionTarget(TargetKind.AT_LEAST, fiber, null, null),
        )
    }
}
