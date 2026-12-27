package com.cookie.meal_planner.application

import com.cookie.meal_planner.domain.*
import org.junit.jupiter.api.Test
import java.time.*
import java.util.UUID

class WeeklyGenerationTest {
    @Test fun invalidFirstExactBatchUsesAnotherSolution() {
        val zero = java.math.BigDecimal.ZERO
        val days = (0..6).map { day ->
            GoalDay(LocalDate.of(2026,12,14).plusDays(day.toLong()),List(4) { Target(zero,zero) },skip=day>0)
        }
        val week = WeekInput(ZoneOffset.UTC,days,listOf(Meal.LUNCH,Meal.DINNER))
        val pool = listOf("a","b").map { id ->
            Candidate(UUID.nameUUIDFromBytes(id.toByteArray()),1,id,id,week.template.toSet(),
                mapOf(2 to Nutrition.ZERO),OutputUnit.SERVING,1,1,null,emptySet(),emptySet(),emptySet(),true)
        }
        var attempts=0
        val verified = WeeklyGeneration().generate(week,pool,1,false,SearchBudget()) {
            if (++attempts==1) null else it
        }
        check(attempts==2 && PlanValidator.valid(week,verified.menus.single()))
        val incomplete = WeeklyGeneration().generate(week,pool,1,true,SearchBudget()) { null }
        check(incomplete.error=="SEARCH_BUDGET_EXHAUSTED" && incomplete.menus.isEmpty())
    }
}
