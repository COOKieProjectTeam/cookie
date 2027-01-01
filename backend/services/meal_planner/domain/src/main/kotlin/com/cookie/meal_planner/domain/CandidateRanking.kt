package com.cookie.meal_planner.domain

import kotlin.math.abs

/** Floating point affects preference ordering only. Feasibility uses exact decimal arithmetic. */
object CandidateRanking {
    private fun share(input: WeekInput, row: Allocation): Double {
        val center = input.days[row.slot.day].targets.firstOrNull()?.center?.toDouble() ?: return 0.0
        val goal = center * row.slot.meal.weight / input.totalWeight
        return (abs(row.nutrition.calories.toDouble() - goal) / goal.coerceAtLeast(1.0)).coerceAtMost(1.0)
    }

    private fun time(input: WeekInput, day: Int, seconds: Long): Double {
        val limit = input.minutes(day)?.let { it * 60L } ?: return 0.0
        return ((seconds-limit).toDouble()/limit.coerceAtLeast(1)).coerceIn(0.0,1.0)
    }

    private fun effort(input: WeekInput, card: Candidate): Double {
        val difficulty = input.difficulty?.let { abs(card.difficulty.ordinal-it.ordinal)/2.0 } ?: 0.0
        val style = if (input.styles.isEmpty() || input.styles.any(card.styles::contains)) 0 else 3
        return 6*difficulty + 4*(card.totalSeconds/10800.0).coerceAtMost(1.0) + style +
            (if (card.favorite) 0 else 5)
    }

    fun priority(input: WeekInput, row: Allocation): Double =
        18*share(input,row) + effort(input,row.candidate) +
            10*time(input,row.slot.day,row.candidate.activeSeconds.toLong()) +
            if (input.batch == BatchPreference.BATCH && !row.candidate.mealPrep) 1 else 0

    fun score(input: WeekInput, menu: Menu): Double {
        if (menu.allocations.isEmpty()) return 0.0
        val rows = menu.allocations
        val minutes = LongArray(7)
        for (cook in menu.cooks) minutes[cook.allocations.minOf { it.slot.day }] += cook.candidate.activeSeconds.toLong()
        val days = input.days.indices.filterNot { input.days[it].skip }
        val quality = days.sumOf { i ->
            val day = input.days[i]
            val total = rows.filter { it.slot.day==i }.fold(day.fixed) { acc,row -> acc+row.nutrition }
            val deviation = day.targets.indices.sumOf { day.targets[it].deviation(total.values[it]) } / 4
            val fiber = day.fiberMinimum?.takeIf { it.signum()>0 }?.let {
                (1-total.fiberG.toDouble()/it.toDouble()).coerceIn(0.0,1.0)
            } ?: 0.0
            32*deviation + 2*fiber + 10*time(input,i,minutes[i])
        } / days.size
        val reuse = 1 - menu.cooks.size.toDouble()/rows.size
        val groups = menu.cooks.map { it.candidate.group }.distinct().size
        return quality + 18*rows.sumOf { share(input,it) }/rows.size +
            14*abs(input.batch.reuse-reuse) + 6*(1-groups.toDouble()/menu.cooks.size) +
            menu.cooks.sumOf { effort(input,it.candidate) }/menu.cooks.size
    }
}
