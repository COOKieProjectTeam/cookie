package com.cookie.user.domain

import java.util.UUID

enum class PlanningMeal { BREAKFAST, LUNCH, DINNER, SNACK }
enum class BatchPreference { FRESH, SOMETIMES, BATCH }
enum class Difficulty { EASY, MEDIUM, HARD }

data class PlanningPreferences(
    val planningRevision: Long,
    val mealTemplate: List<PlanningMeal>,
    val excludedIngredientIds: List<UUID>,
    val weekdayActiveMinutes: Int?,
    val weekendActiveMinutes: Int?,
    val preferredDifficulty: Difficulty?,
    val batchCookingPreference: BatchPreference,
) {
    fun validate() {
        ensure(planningRevision > 0 && mealTemplate.size in 2..4 && mealTemplate.distinct() == mealTemplate)
        ensure(excludedIngredientIds.size <= 256 && excludedIngredientIds.distinct() == excludedIngredientIds)
        ensure(listOfNotNull(weekdayActiveMinutes, weekendActiveMinutes).all { it > 0 })
    }
}
