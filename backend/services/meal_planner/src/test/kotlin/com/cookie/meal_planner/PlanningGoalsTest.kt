package com.cookie.meal_planner

import com.cookie.meal_planner.generated.model.PlanningBatch
import com.cookie.meal_planner.generated.model.PlanningMeal
import com.cookie.meal_planner.generated.model.PlanningPreferences
import com.cookie.meal_planner.integration.PlannerContext
import com.cookie.meal_planner.integration.week
import com.cookie.meal_planner.integration.withHealthGoals
import com.cookie.meal_planner.domain.WeeklySolver
import com.cookie.health.client.generated.model.HealthPlanningDay
import com.cookie.health.client.generated.model.HealthPlanningGoals
import com.cookie.health.client.generated.model.HealthPlanningTargets
import com.cookie.health.client.generated.model.HealthNutritionTarget as HealthTarget
import tools.jackson.databind.json.JsonMapper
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

    private val mapper = JsonMapper.builder().findAndAddModules().build()
    private val point = HealthTarget(HealthTarget.Kind.POINT, center = 2200.toBigDecimal())
    private val upper = HealthTarget(HealthTarget.Kind.UPPER_LIMIT, high = 100.toBigDecimal())
    private val healthGoal = HealthPlanningTargets(3, today, HealthPlanningTargets.Outcome.CALCULATED,
        calories = point, proteinG = upper, fatG = upper, carbsG = upper)
    private val health = HealthPlanningGoals(account, true, dates.map {
        HealthPlanningDay(it.localDate, healthGoal.takeIf { _ -> it.localDate >= today })
    })

    @Test fun delayedOnboardingProjectionDoesNotBlockHealthButOldUserGoalsAreDiscarded() {
        val old = context(dates.map { it.copy(targets = goal) })
        val profile = old.user.copy(onboardingCompleted = false,
            safety = old.user.safety.copy(restrictions = listOf("GLUTEN_FREE"), allergies = listOf("MILK")))
        val merged = profile.withHealthGoals(health, mapper)
        val week = old.copy(user = merged).week()
        assertThat(merged.goal).isNull()
        assertThat(week.restrictions).containsExactly("GLUTEN_FREE")
        assertThat(week.allergies).containsExactly("MILK")
        assertThat(week.days[2].skip).isFalse()
        val energy = week.days[2].targets.first()
        assertThat(energy.center).isEqualTo(2200.toBigDecimal())
        assertThat(energy.low).isNull()
        assertThat(energy.high).isNull()
        assertThat(energy.contains(2243.toBigDecimal())).isTrue()
        assertThat(energy.deviation(2243.toBigDecimal())).isLessThan(energy.deviation(2400.toBigDecimal()))
        val revised = health.copy(days = health.days.map {
            if (it.localDate == today) it.copy(goal = healthGoal.copy(revision = 4)) else it
        })
        assertThat(profile.withHealthGoals(revised, mapper).contextDigest).isNotEqualTo(merged.contextDigest)
    }

    @Test fun missingPausedOrNonNumericDateAllowsManualUseOnly() {
        val old = context(dates.map { it.copy(targets = goal) })
        for (blocked in listOf(null, HealthPlanningTargets.Outcome.NO_CALORIE_GOAL, HealthPlanningTargets.Outcome.PAUSED)) {
            val withheld = health.copy(days = health.days.map {
                if (it.localDate == today) it.copy(goal = blocked?.let { state -> HealthPlanningTargets(4, today, state) }) else it
            })
            val current = old.copy(user = old.user.withHealthGoals(withheld, mapper))
            assertThat(assertThrows<MealPlannerFailure> { current.week() }.code).isEqualTo("NO_CALORIE_GOAL")
            val manual = current.week(requireGoals = false)
            assertThat(manual.days[1].manualOnly).isTrue()
            assertThat(manual.days[1].targets).isEmpty()
            assertThat(WeeklySolver().solve(manual, emptyList(), 1L).error).isEqualTo("NO_CALORIE_GOAL")
        }
    }

    @Test fun rejectsCrossAccountDatesGapsAndFutureRevisions() {
        val old = context(dates).user
        val wrongDay = health.days.toMutableList().apply { set(2, get(1)) }
        val future = health.days.toMutableList().apply {
            set(1, get(1).copy(goal = healthGoal.copy(effectiveFrom = today.plusDays(1))))
        }
        for (invalid in listOf(health.copy(accountId = UUID.randomUUID()), health.copy(days = wrongDay),
            health.copy(days = future), health.copy(days = health.days.dropLast(1)), health.copy(hasAcceptedGoal = false))) {
            assertThrows<IllegalArgumentException> { old.withHealthGoals(invalid, mapper) }
        }
    }
}
