package com.cookie.mobile.food

import com.cookie.mobile.generated.model.DiaryRecipeSource
import com.cookie.mobile.generated.model.MealPlanDay
import com.cookie.mobile.generated.model.PlannedCook
import com.cookie.mobile.generated.model.RecipeOutputAmount
import kotlinx.datetime.LocalDate
import kotlinx.datetime.daysUntil
import kotlin.math.abs

/** Preselect a plan item for review. Selection alone never starts or completes a session. */
fun plannedDiarySource(
    days: List<MealPlanDay>,
    cook: PlannedCook,
    eatenOn: LocalDate,
    itemId: String? = null,
    useCompletedBatch: Boolean = false,
): DiaryRecipeSource? {
    val candidates = days.flatMap { day ->
        day.items.filter { it.plannedCookId == cook.plannedCookId &&
            if (itemId == null) it.completion != "SKIPPED" else it.planItemId == itemId }
            .map { day to it }
    }
    val (day,item) = candidates.minWithOrNull(compareBy(
        { abs(eatenOn.daysUntil(it.first.date)) }, { it.first.date }, { it.second.position }
    )) ?: return null
    if (useCompletedBatch) require(cook.status == "COMPLETED" && cook.sessionId != null && cook.sessionVersion != null)
    return DiaryRecipeSource(
        selection = if (useCompletedBatch) null else cook.selection,
        cookingSessionId = if (useCompletedBatch) cook.sessionId else null,
        cookingSessionVersion = if (useCompletedBatch) cook.sessionVersion else null,
        planId = day.planId, planRevision = day.revision, planItemId = item.planItemId,
        plannedCookId = cook.plannedCookId,
        plannedAmount = RecipeOutputAmount(item.amount, RecipeOutputAmount.Unit.valueOf(item.unit)),
    )
}
