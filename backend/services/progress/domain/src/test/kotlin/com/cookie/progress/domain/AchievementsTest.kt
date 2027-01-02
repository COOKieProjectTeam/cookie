package com.cookie.progress.domain

import java.math.BigDecimal
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class AchievementsTest {
    private fun range(low: String, high: String) =
        GoalBand(GoalKind.RANGE, low.toBigDecimal(), high = high.toBigDecimal())

    private val goal = NutritionGoal(
        calories = range("1800", "2200"),
        protein = range("80", "110"),
        fat = range("55", "75"),
        carbs = GoalBand(GoalKind.UPPER_LIMIT, high = "100".toBigDecimal()),
        fiber = GoalBand(GoalKind.AT_LEAST, low = "30".toBigDecimal()),
    )
    private val food = FoodFacts(
        mealCount = 1,
        hasFoodEntries = true,
        calories = "1800.000".toBigDecimal(),
        protein = "110.00".toBigDecimal(),
        fat = "55.00".toBigDecimal(),
        carbs = "100.000".toBigDecimal(),
    )
    private val missedDinner = food.copy(calories = "2200.0001".toBigDecimal())
    private val empty = FoodFacts(0, false, null, null, null, null)

    @Test
    fun onlyClosingChangesTheConfirmedStreakAndRecord() {
        val yesterday = Streak(7, 7)
        val changes = listOf(empty, food, food.copy(mealCount = 2), missedDinner, empty, food.copy(calories = BigDecimal.ZERO))
        assertEquals(listOf(7L, 8L, 8L, 8L, 7L, 8L), changes.map { yesterday.provisional(assessDay(it, goal, false)) })
        assertEquals(7L, yesterday.best)
        assertEquals(Streak(8, 8), yesterday.close(assessDay(food, goal, false)))
        assertEquals(Streak(8, 8), yesterday.close(assessDay(missedDinner, goal, false)))
        assertEquals(Streak(0, 7), yesterday.close(assessDay(empty, goal, false)))
    }

    @Test
    fun allFourBoundsAreInclusiveAndComparedBeforeRounding() {
        val hit = Achievement(DayOutcome.MACROS_MET, 1, true)
        assertEquals(hit, assessDay(food, goal, false))
        assertEquals(hit, assessDay(food.copy(carbs = BigDecimal.ZERO, calories = "2200".toBigDecimal()), goal, false))
        val outside = listOf(
            missedDinner,
            food.copy(protein = "79.9999".toBigDecimal()),
            food.copy(fat = "54.9999".toBigDecimal()),
            food.copy(carbs = "100.0001".toBigDecimal()),
        )
        outside.forEach {
            assertEquals(Achievement(DayOutcome.OUT_OF_TARGET, 1, false), assessDay(it, goal, false))
        }
    }

    @Test
    fun everyMacroMustBeKnownAndAtLeastOneFoodEntryMustExist() {
        val insufficient = Achievement(DayOutcome.INSUFFICIENT_DATA, 0, null)
        val missing = listOf(
            food.copy(hasFoodEntries = false),
            food.copy(calories = null),
            food.copy(protein = null),
            food.copy(fat = null),
            food.copy(carbs = null),
        )
        missing.forEach { assertEquals(insufficient.copy(credit = if (it.hasFoodEntries) 1 else 0), assessDay(it, goal, false)) }
        assertEquals(DayOutcome.OUT_OF_TARGET, assessDay(food.copy(calories = BigDecimal.ZERO), goal, false).outcome)
    }

    @Test
    fun cheatDayFreezesBothStreaksAndRetainsObservedMacros() {
        val streak = Streak(7, 7)
        for ((intake, met) in listOf(food to true, missedDinner to false, empty to null)) {
            val frozen = assessDay(intake, goal, true)
            assertEquals(7L, streak.provisional(frozen))
            assertEquals(streak, streak.close(frozen))
            assertEquals(0, frozen.credit)
            assertEquals(met, frozen.macrosMet)
            assertEquals("CHEAT_DAY_FROZEN", frozen.outcome.name)
            assertEquals(Streak(8, 8), streak.close(frozen).close(assessDay(food, goal, false)))
        }
    }

    @Test
    fun firstCheatDayStartsAtZeroAndRemovingItRestoresOrdinaryScoring() {
        val frozen = assessDay(food, goal, true)
        assertEquals(0L, Streak().provisional(frozen))
        assertEquals(Streak(0, 0), Streak().close(frozen))
        val streak = Streak(7, 10)
        assertEquals(streak, streak.close(frozen))
        assertEquals(8L, streak.provisional(assessDay(food, goal, false)))
        assertEquals(Streak(8, 10), streak.close(assessDay(food, goal, false)))
        assertEquals(Streak(8, 10), streak.close(assessDay(missedDinner, goal, false)))
    }

    @Test
    fun pointsAndPersonalReferencesDoNotAffectFoodCredits() {
        val point = GoalBand(GoalKind.POINT, center = 2200.toBigDecimal())
        assertEquals(43.toBigDecimal(), point.difference(2243.toBigDecimal()))
        assertEquals((-12).toBigDecimal(), point.difference(2188.toBigDecimal()))
        assertNull(point.difference(null))
        assertNull(point.withinBounds(2200.toBigDecimal()))
        assertNull(goal.protein.withinBounds(null))
        assertEquals(true, goal.carbs.withinBounds(BigDecimal.ZERO))
        assertEquals(false, goal.carbs.withinBounds(101.toBigDecimal()))
        assertEquals(true, goal.fiber?.withinBounds(30.toBigDecimal()))
        assertEquals(false, goal.fiber?.withinBounds(29.toBigDecimal()))
        assertEquals(true, goal.calories.withinBounds(1800.toBigDecimal()))
        assertNull(goal.calories.difference(food.calories))
        for (reference in listOf(goal.copy(calories = point), goal.copy(personalOnly = true), goal.copy(fat = point))) {
            for (day in listOf(food, empty, missedDinner)) for (cheat in listOf(true, false)) {
                val outcome = if (cheat) DayOutcome.CHEAT_DAY_FROZEN else DayOutcome.NOT_APPLICABLE
                assertEquals(Achievement(outcome, if (!cheat && day.hasFoodEntries) 1 else 0, null), assessDay(day, reference, cheat))
            }
        }
    }

    @Test
    fun diaryStartsWithoutAGoalAndIgnoresWaterOrEmptyMeals() {
        val noGoal = assessDay(food, null, true)
        assertEquals(Achievement(DayOutcome.CHEAT_DAY_FROZEN, 0, null), noGoal)
        assertEquals(7L, Streak(7, 9).provisional(noGoal))
        assertEquals(Streak(8, 9), Streak(7, 9).close(assessDay(food.copy(calories = BigDecimal.ZERO), null, false)))
        assertEquals(Streak(0, 9), Streak(7, 9).close(assessDay(empty.copy(mealCount = 1), null, false)))
        assertEquals(Streak(7, 9), Streak(7, 9).close(noGoal))
        val first = Streak()
        assertEquals(0L, first.provisional(assessDay(empty, goal, false)))
        assertEquals(1L, first.provisional(assessDay(food, goal, false)))
        assertEquals(Streak(1, 1), first.close(assessDay(food, goal, false)))
    }
}
