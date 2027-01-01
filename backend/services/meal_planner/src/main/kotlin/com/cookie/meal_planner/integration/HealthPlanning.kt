package com.cookie.meal_planner.integration

import tools.jackson.databind.ObjectMapper
import com.cookie.health.client.generated.model.HealthNutritionTarget as HealthTarget
import com.cookie.health.client.generated.model.HealthPlanningGoals
import com.cookie.health.client.generated.model.HealthPlanningTargets
import com.cookie.user.client.generated.model.HealthNutritionTarget
import com.cookie.user.client.generated.model.PlanningContext
import com.cookie.user.client.generated.model.PlanningTargets
import java.security.MessageDigest
import java.util.HexFormat

/** Convert only at the version-one Planner snapshot boundary to keep published weeks readable. */
private fun HealthTarget.snapshot() =
    HealthNutritionTarget(HealthNutritionTarget.Kind.valueOf(kind.name), low, center, high)

private fun HealthPlanningTargets.snapshot() = PlanningTargets(
    revision, effectiveFrom, PlanningTargets.Outcome.valueOf(outcome.name), id,
    calories?.snapshot(), proteinG?.snapshot(), fatG?.snapshot(), carbsG?.snapshot(), fiberG?.snapshot(),
)

/** Discard both compact and expanded goals from older User servers. A missing date never inherits. */
internal fun PlanningContext.withHealthGoals(health: HealthPlanningGoals, mapper: ObjectMapper): PlanningContext {
    require(health.accountId == accountId && health.days.size == days.size)
    val resolved = days.zip(health.days) { day, entry ->
        require(entry.localDate == day.localDate)
        entry.goal?.let { require(health.hasAcceptedGoal && it.revision > 0 && it.effectiveFrom <= day.localDate) }
        day.copy(targets = if (day.closed || day.travelSkipped) null else entry.goal?.snapshot())
    }
    // A worker must detect a changed goal even when the profile and all exclusions are unchanged.
    val input = mapper.writeValueAsBytes(listOf(contextDigest, health))
    val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input))
    return copy(goal = null, days = resolved, contextDigest = digest,
        goalRevision = resolved.maxOf { it.targets?.revision ?: 0L },
        onboardingCompleted = health.hasAcceptedGoal)
}
