package com.cookie.meal_planner

import com.cookie.meal_planner.generated.model.PlanningBatch
import com.cookie.meal_planner.generated.model.PlanningMeal
import com.cookie.meal_planner.generated.model.PlanningPreferences
import com.cookie.meal_planner.integration.PlannerContext
import com.cookie.meal_planner.integration.week
import com.cookie.user.client.generated.model.*
import com.cookie.user.client.generated.model.PlanningDay.CalendarState.*
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

class PlanningGoalsTest {
    private val today = LocalDate.parse("2026-12-15")
    private val opened = today.atStartOfDay().atOffset(ZoneOffset.UTC)
    private val account = UUID.randomUUID()
    private fun range(center: Int) = HealthNutritionTarget(HealthNutritionTarget.Kind.RANGE,
        (center - 10).toBigDecimal(), center.toBigDecimal(), (center + 10).toBigDecimal())
    private val goal = PlanningTargets(2, today, PlanningTargets.Outcome.CALCULATED,
        calories = range(2100), proteinG = range(120), fatG = range(80),
        carbsG = HealthNutritionTarget(HealthNutritionTarget.Kind.UPPER_LIMIT, high = 100.toBigDecimal()),
        fiberG = HealthNutritionTarget(HealthNutritionTarget.Kind.AT_LEAST, low = 30.toBigDecimal()))
    private val dates = List(7) { i ->
        PlanningDay(today.plusDays(i - 1L), i == 2, 0, when (i) {
            0 -> CLOSED
            1 -> OPEN
            3 -> TRAVEL_SKIPPED
            else -> FUTURE
        })
    }

    private fun context(days: List<PlanningDay>, shared: PlanningTargets? = goal) = PlannerContext(
        PlanningContext(account, 1, 1, 2, 0, "digest", true,
            PlanningCalendar(account, 1, "UTC", today, opened, opened.plusDays(1), "UTC", false),
            CookingRestrictions(account, 1, emptyList(), emptyList(), emptyList()), emptyList(), days, shared),
        PlanningPreferences(1, listOf(PlanningMeal.LUNCH, PlanningMeal.DINNER), emptyList(), PlanningBatch.FRESH))

    @Test fun resolvesRangesAndLimitsOnlyForEditableDates() {
        val previous = goal.copy(revision = 1, calories = range(2200))
        val days = dates.map { if (it.localDate == today) it.copy(targets = previous) else it }
        val week = context(days).week()
        assertThat(week.days[0].skip).isTrue()
        assertThat(week.days[3].skip).isTrue()
        assertThat(week.days[1].targets.first().center).isEqualTo(2200.toBigDecimal())
        val cheat = week.days[2]
        assertThat(cheat.targets.first().low).isEqualTo(2090.toBigDecimal())
        assertThat(cheat.targets.first().high).isEqualTo(2110.toBigDecimal())
        assertThat(cheat.targets.last().low).isNull()
        assertThat(cheat.targets.last().high).isEqualTo(100.toBigDecimal())
        assertThat(cheat.fiberMinimum).isEqualTo(30.toBigDecimal())
        val expanded = days.map { it.copy(targets = it.targets ?: goal) }
        assertThat(context(expanded, null).week()).isEqualTo(week)
    }

    @Test fun missingOrExplicitlyUnavailableTargetsNeverInheritAnotherDatesGoal() {
        val expanded = dates.map { it.copy(targets = goal) }.toMutableList()
        expanded[2] = dates[2]
        assertThat(assertThrows<MealPlannerFailure> { context(expanded, null).week() }.code)
            .isEqualTo("NO_CALORIE_GOAL")
        for (outcome in listOf(PlanningTargets.Outcome.NO_CALORIE_GOAL, PlanningTargets.Outcome.LEGACY_POINT)) {
            expanded[2] = dates[2].copy(targets = goal.copy(outcome = outcome))
            assertThat(assertThrows<MealPlannerFailure> { context(expanded).week() }.code)
                .isEqualTo("NO_CALORIE_GOAL")
        }
    }

    @Test fun cannotSkipFutureMealsByMarkingADateClosed() {
        val days = dates.toMutableList()
        days[2] = days[2].copy(calendarState = CLOSED)
        assertThat(assertThrows<MealPlannerFailure> { context(days).week() }.code)
            .isEqualTo("DEPENDENCY_UNAVAILABLE")
    }
}
