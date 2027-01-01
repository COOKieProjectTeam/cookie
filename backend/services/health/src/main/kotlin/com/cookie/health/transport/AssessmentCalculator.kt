package com.cookie.health.transport

import com.cookie.health.domain.*
import com.cookie.health.generated.model.HealthAssessmentInput
import com.cookie.health.generated.model.HealthAssessmentPreview
import com.cookie.health.generated.model.HealthNutritionTarget
import com.cookie.health.persistence.conflict
import com.cookie.user.client.generated.model.HealthProfile
import java.math.BigDecimal
import java.time.LocalDate

internal fun HealthProfile.inputs(input: HealthAssessmentInput, weight: BigDecimal) = AssessmentInputs(
    AssessmentSex.valueOf(sex ?: conflict("PROFILE_INCOMPLETE")),
    birthDate ?: conflict("PROFILE_INCOMPLETE"),
    heightCm?.toBigDecimal() ?: conflict("PROFILE_INCOMPLETE"), weight, input.targetWeightKg, input.weeklyChangeKg,
    AssessmentActivity.valueOf(activity ?: conflict("PROFILE_INCOMPLETE")), MacroProfile.BALANCED,
    !input.individualApproach,
    input.manual?.let { ManualTargets(it.calories.domain(), it.proteinG.domain(), it.fatG.domain(), it.carbsG.domain()) },
    input.waterMl, input.unintentionalLoss == true,
)

private fun HealthNutritionTarget.domain(): NutritionTarget {
    if (kind == HealthNutritionTarget.Kind.LEGACY_POINT) throw InvalidAssessment("manual")
    return NutritionTarget(TargetKind.valueOf(kind.value), low, center, high)
}

internal fun Assessment.preview(date: LocalDate) = HealthAssessmentPreview(
    outcome = HealthAssessmentPreview.Outcome.forValue(outcome.name),
    policyVersion = AssessmentPolicy.VERSION, assessmentDate = date, waterMl = waterMl,
    personalOnly = personalOnly, eerKcal = eerKcal,
    reason = reason?.let { HealthAssessmentPreview.Reason.forValue(it.name) },
    calories = calories?.dto(), proteinG = proteinG?.dto(), fatG = fatG?.dto(),
    carbsG = carbsG?.dto(), fiberG = fiberG?.dto(),
)

private fun NutritionTarget.dto() = HealthNutritionTarget(
    kind = HealthNutritionTarget.Kind.forValue(kind.name), low = low, center = center, high = high,
)
