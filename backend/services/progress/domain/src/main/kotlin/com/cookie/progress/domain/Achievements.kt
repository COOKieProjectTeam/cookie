package com.cookie.progress.domain

import java.math.BigDecimal

enum class DayOutcome { MACROS_MET, CHEAT_DAY_FROZEN, CHEAT_DAY_CREDIT, OUT_OF_TARGET, INSUFFICIENT_DATA, NOT_APPLICABLE }

data class FoodFacts(
    val mealCount: Long,
    val hasFoodEntries: Boolean,
    val calories: BigDecimal?,
    val protein: BigDecimal?,
    val fat: BigDecimal?,
    val carbs: BigDecimal?,
    val fiber: BigDecimal? = null,
) {
    init {
        require(mealCount >= 0)
        require(!hasFoodEntries || mealCount > 0)
    }
}

enum class GoalKind { RANGE, UPPER_LIMIT, AT_LEAST, POINT }

data class GoalBand(
    val kind: GoalKind,
    val low: BigDecimal? = null,
    val center: BigDecimal? = null,
    val high: BigDecimal? = null,
) {
    init {
        when (kind) {
            GoalKind.POINT -> require(center != null && low == null && high == null)
            GoalKind.RANGE -> require(low != null && high != null && low <= high)
            GoalKind.UPPER_LIMIT -> require(high != null)
            GoalKind.AT_LEAST -> require(low != null)
        }
    }

    fun difference(value: BigDecimal?): BigDecimal? =
        if (kind == GoalKind.POINT) value?.subtract(requireNotNull(center)) else null

    fun withinBounds(value: BigDecimal?): Boolean? = if (value == null) null else when (kind) {
        GoalKind.POINT -> null
        GoalKind.RANGE -> value >= requireNotNull(low) && value <= requireNotNull(high)
        GoalKind.UPPER_LIMIT -> value <= requireNotNull(high)
        GoalKind.AT_LEAST -> value >= requireNotNull(low)
    }
}

data class NutritionGoal(
    val calories: GoalBand,
    val protein: GoalBand,
    val fat: GoalBand,
    val carbs: GoalBand,
    val fiber: GoalBand? = null,
    val personalOnly: Boolean = false,
) {
    val gradable = !personalOnly && listOf(calories, protein, fat, carbs).none { it.kind == GoalKind.POINT }
}

data class Achievement(val outcome: DayOutcome, val credit: Int, val macrosMet: Boolean?) {
    init {
        require(credit in 0..1)
        if (outcome == DayOutcome.CHEAT_DAY_FROZEN) require(credit == 0)
    }
}

fun diaryCredit(food: FoodFacts, cheatDay: Boolean) = if (food.hasFoodEntries && !cheatDay) 1 else 0

fun assessDay(food: FoodFacts, goal: NutritionGoal?, cheatDay: Boolean): Achievement {
    val macrosMet = if (goal != null && goal.gradable && food.hasFoodEntries && food.calories != null &&
        food.protein != null && food.fat != null && food.carbs != null
    ) {
        goal.calories.withinBounds(food.calories) == true && goal.protein.withinBounds(food.protein) == true &&
            goal.fat.withinBounds(food.fat) == true && goal.carbs.withinBounds(food.carbs) == true
    } else null
    val outcome = when {
        cheatDay -> DayOutcome.CHEAT_DAY_FROZEN
        goal == null || !goal.gradable -> DayOutcome.NOT_APPLICABLE
        macrosMet == true -> DayOutcome.MACROS_MET
        macrosMet == false -> DayOutcome.OUT_OF_TARGET
        else -> DayOutcome.INSUFFICIENT_DATA
    }
    return Achievement(outcome, diaryCredit(food, cheatDay), macrosMet)
}

data class Streak(val confirmed: Long? = null, val best: Long = 0) {
    fun provisional(assessment: Achievement): Long = (confirmed ?: 0L) + assessment.credit

    fun close(assessment: Achievement): Streak {
        val length = when {
            assessment.outcome == DayOutcome.CHEAT_DAY_FROZEN -> confirmed ?: 0L
            assessment.credit == 1 -> provisional(assessment)
            else -> 0L
        }
        return Streak(length, maxOf(best, length))
    }
}
