package com.cookie.meal_planner.domain

/** Independent of search state. Also run after reconstructing the exact Recipe response. */
object PlanValidator {
    fun valid(input: WeekInput, menu: Menu): Boolean {
        val rows = menu.allocations
        if (rows.size != input.slots.size || rows.map { it.slot }.toSet() != input.slots.toSet()) return false
        if (menu.cooks.map { it.candidate.recipeId }.distinct().size != menu.cooks.size) return false
        for (cook in menu.cooks) {
            val card = cook.candidate
            val parts = cook.allocations
            if (!card.eligible(input) || parts.isEmpty()) return false
            if (parts.any { it.candidate != card || it.slot.meal !in card.meals || !card.permits(it.halves) }) return false
            val halves=parts.sumOf { it.halves }
            if (halves>19998 || halves%2!=0) return false
            if (parts.sumOf { card.amount(it.halves) }.compareTo(cook.expectedYield.toBigDecimal())!=0) return false
            val dates = parts.map { input.days[it.slot.day].date }
            if (dates.min()!=dates.max() && card.policy?.permits(dates.min(),dates.max(),input)!=true) return false
        }
        return input.days.indices.all { index ->
            val day = input.days[index]
            day.accepts(rows.filter { it.slot.day == index }.fold(day.fixed) { total,row -> total + row.nutrition })
        }
    }
}
