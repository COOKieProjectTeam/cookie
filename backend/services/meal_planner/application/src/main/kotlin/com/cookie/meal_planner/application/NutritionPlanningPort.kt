package com.cookie.meal_planner.application

import com.cookie.meal_planner.domain.DayFacts
import java.time.LocalDate
import java.util.UUID

/** Null means the provider cannot certify a complete snapshot. Never synthesize empty days. */
fun interface NutritionPlanningPort {
    fun day(account: UUID,date: LocalDate,items:List<UUID>,delegatedToken:String): DayFacts?
}
