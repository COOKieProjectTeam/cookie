package com.cookie.health.domain

import java.math.BigDecimal
import java.time.LocalDate

// Match User's plusYears access check for 29 February birthdays and month ends.
internal fun completedMonths(birthDate: LocalDate, day: LocalDate): Int {
    val months = (day.year - birthDate.year) * 12 + day.monthValue - birthDate.monthValue
    return if (birthDate.plusMonths(months.toLong()) > day) months - 1 else months
}

/** Applicability checks, not clinical diagnoses. Compare mass to BMI × height² before rounding. */
internal class BodySize(
    sex: AssessmentSex,
    birthDate: LocalDate,
    day: LocalDate,
    private val heightCm: BigDecimal,
) {
    private val months = completedMonths(birthDate, day)
    private val cutoffs = if (months >= 240) adult else youth.getValue(sex to months)
    private val squareMetres = heightCm.movePointLeft(2).pow(2)

    fun below(weightKg: BigDecimal, bmi: BigDecimal) = weightKg < bmi * squareMetres
    fun underweight(weightKg: BigDecimal) = below(weightKg, cutoffs.lower)
    fun elevated(weightKg: BigDecimal) = !below(weightKg, cutoffs.upper)

    // WHO STEPS instrument limits apply to adults only. Atypical facts remain recordable.
    fun inSurveyRange(weightKg: BigDecimal): Boolean = months < 240 ||
        heightCm in 100.toBigDecimal()..270.toBigDecimal() &&
        weightKg in 20.toBigDecimal()..350.toBigDecimal() &&
        !below(weightKg, 11.toBigDecimal()) && weightKg <= 75.toBigDecimal() * squareMetres

    fun supportsCurrent(weightKg: BigDecimal): Boolean =
        inSurveyRange(weightKg) && !underweight(weightKg) &&
            (cutoffs.severe == null || below(weightKg, cutoffs.severe))

    private data class Cutoffs(val lower: BigDecimal, val upper: BigDecimal, val severe: BigDecimal? = null)

    private companion object {
        val adult = Cutoffs("18.5".toBigDecimal(), 25.toBigDecimal())

        // CDC BMI-for-age. Each half-month row covers one completed month (see domain README).
        val youth by lazy {
            checkNotNull(BodySize::class.java.getResourceAsStream("cdc-bmi.csv")).bufferedReader().useLines { rows ->
                rows.drop(1).associate { line ->
                    val (sex, age, p5, p85, p95) = line.split(',')
                    val category = when (sex) {
                        "1" -> AssessmentSex.MALE
                        "2" -> AssessmentSex.FEMALE
                        else -> error("Unexpected CDC sex code")
                    }
                    val severe = minOf(35.toBigDecimal(), "1.2".toBigDecimal() * p95.toBigDecimal())
                    (category to age.substringBefore('.').toInt()) to Cutoffs(p5.toBigDecimal(), p85.toBigDecimal(), severe)
                }
            }
        }
    }
}
