package com.cookie.health.domain

import java.time.LocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue

class AssessmentPolicyTest {
    @Test
    fun eer2023AdultGolden8() {
        val expected = listOf("2520.17", "2713.37", "2902.02", "3148.62", "2166.70", "2337.27", "2475.55", "2722.63")
        val actual = AssessmentSex.entries.flatMap { sex ->
            AssessmentActivity.entries.map {
                AssessmentPolicy.estimate(sex, it, 30, 170.toBigDecimal(), 70.toBigDecimal())
            }
        }
        assertEquals(expected.map(String::toBigDecimal), actual)
    }

    @Test
    fun exactFloorAndExplicitMaintenance() {
        fun recommend(eer: String, rate: String) =
            AssessmentPolicy.recommend(eer.toBigDecimal(), rate.toBigDecimal())
        assertEquals(1500.toBigDecimal(), recommend("1875", "-0.25").calories?.low)
        assertEquals(AssessmentOutcome.MAINTENANCE_PREVIEW_AVAILABLE, recommend("1800", "-0.25").outcome)
        assertEquals(1700.toBigDecimal(), recommend("1800", "0").calories?.low)
        assertEquals(AssessmentOutcome.NO_CALORIE_GOAL, recommend("1599.49", "0").outcome)
        assertEquals(1500.toBigDecimal(), recommend("1599.50", "0").calories?.low)
        assertEquals(1500.toBigDecimal(), recommend("1325", "+0.25").calories?.low)
    }

    private val adult = AssessmentInputs(
        AssessmentSex.MALE, LocalDate.of(1996, 11, 18), 180.toBigDecimal(), 85.toBigDecimal(), null,
        0.toBigDecimal(), AssessmentActivity.INACTIVE, MacroProfile.BALANCED, true,
    )
    private val date = adult.birthDate.plusYears(30)
    private fun assess(input: AssessmentInputs, day: LocalDate = date) = AssessmentPolicy.assess(input, day)
    private fun invalid(field: String, block: () -> Unit) {
        assertEquals(field, assertThrows(InvalidAssessment::class.java) { block() }.field)
    }
    private fun point(value: String) = NutritionTarget(TargetKind.POINT, null, value.toBigDecimal(), null)
    private fun range(low: Int, high: Int, center: Int? = null) =
        NutritionTarget(TargetKind.RANGE, low.toBigDecimal(), center?.toBigDecimal(), high.toBigDecimal())
    private val manual = ManualTargets(point("2200"), point("150"), point("80"), point("220"))
    private val loss = adult.copy(targetWeightKg = 75.toBigDecimal(), weeklyChangeKg = "-0.25".toBigDecimal())

    @Test
    fun balancedOnlyWithOptionalWater() {
        for (profile in MacroProfile.entries - MacroProfile.BALANCED) {
            invalid("macroProfile") { assess(adult.copy(macroProfile = profile)) }
        }
        val balanced = AssessmentPolicy.recommend(2300.toBigDecimal(), 0.toBigDecimal())
        assertEquals("115.00".toBigDecimal(), balanced.proteinG?.center)
        assertEquals("76.67".toBigDecimal(), balanced.fatG?.center)
        assertEquals("287.50".toBigDecimal(), balanced.carbsG?.center)
        assertEquals(32.toBigDecimal(), balanced.fiberG?.low)
        assertNull(balanced.waterMl)
        assertEquals(2100, assess(adult.copy(waterMl = 2100)).waterMl)
        invalid("waterMl") { assess(adult.copy(waterMl = 20000)) }
        invalid("waterMl") { assess(adult.copy(waterMl = 0)) }
    }

    @Test
    fun eer2023YouthGolden8AndActivityBoundaries() {
        val expected = listOf("2770.93", "2990.36", "3282.45", "3656.59", "2303.09", "2523.96", "2709.55", "3004.81")
        val actual = AssessmentSex.entries.flatMap { sex ->
            AssessmentActivity.entries.map {
                AssessmentPolicy.estimate(sex, it, 18, 170.toBigDecimal(), 70.toBigDecimal())
            }
        }
        assertEquals(expected.map(String::toBigDecimal), actual)
        val adultCuts = listOf("1.00", "1.53", "1.68", "1.85")
        val youthCuts = listOf("1.00", "1.56", "1.73", "1.92")
        for ((age, cuts) in listOf(18 to youthCuts, 19 to adultCuts)) {
            assertEquals(AssessmentActivity.entries, cuts.map { AssessmentPolicy.activityForPal(age, it.toBigDecimal()) })
            for (i in 1..3) {
                val below = cuts[i].toBigDecimal() - "0.001".toBigDecimal()
                assertEquals(AssessmentActivity.entries[i - 1], AssessmentPolicy.activityForPal(age, below))
            }
            invalid("activity") { AssessmentPolicy.activityForPal(age, "2.50".toBigDecimal()) }
        }
    }

    @Test
    fun separateBirthdayGates() {
        val birth = adult.birthDate
        val fourteen = birth.plusYears(14)
        invalid("birthDate") { assess(adult, fourteen.minusDays(1)) }
        invalid("birthDate") { assess(adult, birth.minusDays(1)) }
        for (day in listOf(fourteen, fourteen.plusDays(1), birth.plusYears(18).minusDays(1))) {
            assertEquals(AssessmentOutcome.CALCULATED, assess(adult, day).outcome)
            invalid("weeklyChangeKg") { assess(loss, day) }
            invalid("manual") { assess(adult.copy(manual = manual), day) }
        }
        for (years in listOf(18L, 19L, 20L)) {
            val birthday = birth.plusYears(years)
            for (day in listOf(birthday, birthday.plusDays(1))) {
                val mine = assess(loss.copy(manual = manual), day)
                assertTrue(mine.personalOnly)
                assertEquals(manual.calories, mine.calories)
                assertEquals(
                    AssessmentPolicy.estimate(adult.sex, adult.activity, years.toInt(), adult.heightCm, adult.currentWeightKg),
                    mine.eerKcal,
                )
            }
        }
        val nineteen = birth.plusYears(19)
        assertEquals(AssessmentOutcome.NO_CALORIE_GOAL, assess(loss, nineteen.minusDays(1)).outcome)
        assertEquals(AssessmentOutcome.NO_CALORIE_GOAL, assess(loss, birth.plusYears(20).minusDays(1)).outcome)
        assertEquals(AssessmentOutcome.CALCULATED, assess(loss, birth.plusYears(20)).outcome)
    }

    @Test
    fun leapDayMatchesProfileGate() {
        val birth = LocalDate.of(2012, 2, 29)
        val input = adult.copy(birthDate = birth)
        invalid("birthDate") { assess(input, LocalDate.of(2026, 2, 27)) }
        assertEquals(AssessmentOutcome.CALCULATED, assess(input, LocalDate.of(2026, 2, 28)).outcome)
        assertTrue(assess(input.copy(manual = manual), LocalDate.of(2030, 2, 28)).personalOnly)
    }

    @Test
    fun cdcCompletedMonthAndSexUntilTwenty() {
        val input = adult.copy(heightCm = 200.toBigDecimal(), currentWeightKg = 74.toBigDecimal())
        val eighteen = adult.birthDate.plusYears(18)
        val twenty = adult.birthDate.plusYears(20)
        assertEquals(AssessmentOutcome.CALCULATED, assess(input, eighteen).outcome)
        assertEquals(AssessmentOutcome.NO_CALORIE_GOAL, assess(input, twenty.minusDays(1)).outcome)
        assertEquals(AssessmentOutcome.CALCULATED, assess(input.copy(sex = AssessmentSex.FEMALE), twenty.minusDays(1)).outcome)
        assertEquals(AssessmentOutcome.CALCULATED, assess(input, twenty).outcome)
        assertNull(assess(input.copy(currentWeightKg = "73.99".toBigDecimal()), twenty).calories)
        assertNull(assess(input.copy(currentWeightKg = 800.toBigDecimal()), eighteen).calories)
        for (months in 168L..239L) for (sex in AssessmentSex.entries) {
            assertEquals(AssessmentOutcome.CALCULATED, assess(adult.copy(sex = sex), adult.birthDate.plusMonths(months)).outcome)
        }
    }

    @Test
    fun directionAndBodySizeApplyAlsoToManualReferences() {
        val gain = adult.copy(currentWeightKg = 70.toBigDecimal(), weeklyChangeKg = "0.25".toBigDecimal())
        assertNull(assess(gain.copy(targetWeightKg = 81.toBigDecimal())).calories)
        assertNull(assess(gain.copy(currentWeightKg = 40.toBigDecimal(), targetWeightKg = 65.toBigDecimal())).calories)
        assertEquals(AssessmentOutcome.CALCULATED, assess(gain.copy(targetWeightKg = "80.99".toBigDecimal())).outcome)
        assertEquals(AssessmentOutcome.CALCULATED, assess(loss.copy(targetWeightKg = 81.toBigDecimal())).outcome)
        val highStart = loss.copy(currentWeightKg = 120.toBigDecimal(), targetWeightKg = 100.toBigDecimal())
        assertEquals(AssessmentOutcome.CALCULATED, assess(highStart).outcome)
        assertNull(assess(loss.copy(manual = manual, targetWeightKg = 40.toBigDecimal())).calories)
        invalid("targetWeightKg") { assess(loss.copy(manual = manual, targetWeightKg = 1.toBigDecimal())) }
        invalid("targetWeightKg") { assess(gain.copy(manual = manual, targetWeightKg = 800.toBigDecimal())) }
        invalid("targetWeightKg") { assess(loss.copy(targetWeightKg = 86.toBigDecimal())) }
        invalid("targetWeightKg") { assess(loss.copy(weeklyChangeKg = 0.toBigDecimal())) }
        invalid("heightCm") { assess(adult.copy(heightCm = "1.8".toBigDecimal())) }
        assertNull(assess(loss.copy(standardAdultPolicyApplies = false, manual = manual)).calories)
        assertNull(assess(loss.copy(unintentionalLoss = true, manual = manual)).calories)
        assertTrue(AssessmentPolicy.validWeight("0.01".toBigDecimal()))
        assertTrue(AssessmentPolicy.validWeight("999.99".toBigDecimal()))
    }

    @Test
    fun manualRoundingAndFullRange() {
        fun evaluate(targets: ManualTargets) = assess(loss.copy(manual = targets))
        assertTrue(evaluate(manual.copy(calories = point("2209"))).personalOnly)
        invalid("calories") { evaluate(manual.copy(calories = point("2210"))) }
        invalid("calories") { evaluate(manual.copy(calories = point("2500"))) }
        assertTrue(evaluate(manual.copy(proteinG = point("150.3"))).personalOnly)
        invalid("calories") { evaluate(manual.copy(proteinG = point("150.4"))) }
        invalid("proteinG") { evaluate(manual.copy(proteinG = point("150.01"))) }
        invalid("carbsG") { evaluate(manual.copy(carbsG = point("-1"))) }
        invalid("fatG") { evaluate(manual.copy(fatG = range(75, 82, 85))) }
        assertTrue(evaluate(manual.copy(calories = range(2100, 2300, 2150))).personalOnly)
        invalid("calories") { evaluate(manual.copy(calories = range(2300, 2500))) }
        invalid("calories") { evaluate(manual.copy(calories = range(2100, 3000, 2200))) }
        assertNull(evaluate(manual.copy(calories = range(1499, 2300, 2200))).calories)
        assertTrue(evaluate(manual.copy(calories = range(1500, 2300, 2200))).personalOnly)
        val cap = NutritionTarget(TargetKind.UPPER_LIMIT, null, null, 300.toBigDecimal())
        assertTrue(evaluate(manual.copy(carbsG = cap)).personalOnly)
        invalid("calories") { evaluate(manual.copy(carbsG = cap.copy(high = 200.toBigDecimal()))) }
        val huge = manual.copy(calories = point("220000"), proteinG = point("15000"), fatG = point("8000"), carbsG = point("22000"))
        assertTrue(assess(adult.copy(manual = huge)).personalOnly)
    }
}
