package com.cookie.meal_planner.application

import com.cookie.meal_planner.domain.*

/** A provider may reject an individual solution. Changed revisions must abort the entire attempt. */
class WeeklyGeneration(private val solver: WeeklySolver = WeeklySolver()) {
    fun generate(input: WeekInput, pool: List<Candidate>, seed: Long, truncated: Boolean,
                 budget: SearchBudget, resolve: (Menu) -> Menu?): SearchResult {
        val result = solver.solve(input,pool,seed,budget,truncated)
        if (result.menus.isEmpty()) return result
        for (proposed in result.menus) {
            val exact = resolve(proposed) ?: continue
            if (exact.cooks.map { it.candidate.digest }.toSet() != proposed.cooks.map { it.candidate.digest }.toSet()) continue
            if (exact.allocations.associate { it.slot to (it.candidate.review to it.halves) } !=
                proposed.allocations.associate { it.slot to (it.candidate.review to it.halves) }) continue
            if (PlanValidator.valid(input,exact)) return result.copy(menus=listOf(exact))
        }
        return result.copy(menus=emptyList(),error=if (result.incomplete) "SEARCH_BUDGET_EXHAUSTED" else "TARGETS_NOT_REACHED")
    }
}
