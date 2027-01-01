package com.cookie.meal_planner.domain

import java.math.BigDecimal
import java.time.Duration
import java.util.UUID

data class SearchBudget(
    val states: Int = 500_000, val duration: Duration = Duration.ofSeconds(15),
    val initialWidth: Int = 48, val maxWidth: Int = 96, val solutions: Int = 8,
) {
    init { require(states >= 0 && !duration.isNegative && initialWidth in 1..maxWidth && solutions > 0) }
}

data class SearchResult(
    val menus: List<Menu>, val error: String?, val states: Int, val incomplete: Boolean,
    val pruned: Map<String,Int>,
)

/** Each invocation owns its budget, ordered domains and backtracking state. */
class WeeklySolver(private val nanoTime: () -> Long = System::nanoTime) {
    fun solve(input: WeekInput, pool: List<Candidate>, seed: Long,
              budget: SearchBudget = SearchBudget(), truncated: Boolean = false): SearchResult {
        if (input.days.any { it.manualOnly }) return SearchResult(emptyList(), "NO_CALORIE_GOAL", 0, false, emptyMap())
        val started = nanoTime()
        val cards = pool.filter { it.eligible(input) }.sortedWith(compareBy({ it.recipeId },{ it.digest }))
            .distinctBy { it.digest }
        val slots = input.slots
        if (cards.isEmpty() && slots.isNotEmpty()) return SearchResult(emptyList(),when {
            truncated -> "SEARCH_BUDGET_EXHAUSTED"
            pool.isEmpty() -> "CATALOG_EMPTY"
            else -> "NO_ELIGIBLE_RECIPES"
        },0,truncated,emptyMap())
        val best = mutableListOf<Pair<Double,Menu>>()
        var visited = 0
        var limited = false
        var shortened = false
        val pruned = mutableMapOf<String,Int>()
        fun cut(reason: String) { pruned[reason]=(pruned[reason] ?: 0)+1 }
        fun timeExpired() = nanoTime()-started >= budget.duration.toNanos() || Thread.currentThread().isInterrupted
        fun stop(): Boolean {
            if (best.size >= budget.solutions) return true
            if (visited >= budget.states || timeExpired()) limited=true
            return limited
        }
        // Keep only the best portion cost per card for domain truncation. All valid sizes remain searchable.
        val ranked = slots.map { slot ->
            cards.asSequence().filter { slot.meal in it.meals }.mapNotNull { card ->
                val sizes = (1..4).filter(card::permits).map { Allocation(slot,card,it) }
                    .map { it to CandidateRanking.priority(input,it) }.sortedBy { it.second }
                if (sizes.isEmpty()) null else Ranked(sizes.map { it.first },sizes.first().second,
                    java.util.Random(seed xor card.recipeId.mostSignificantBits xor card.recipeId.leastSignificantBits).nextLong())
            }.sortedWith(compareBy<Ranked>({ it.cost },{ it.tie },{ it.rows.first().candidate.digest })).toList()
        }
        val assigned = arrayOfNulls<Allocation>(slots.size)
        val totals = input.days.map { it.fixed }.toTypedArray()
        val groups = mutableMapOf<UUID,MutableList<Allocation>>()

        fun searchWidth(width: Int, maxStates: Int) {
            val domains = ranked.map { list -> list.take(width).flatMap { it.rows } }
            shortened = ranked.any { it.size > width }
            if (domains.any { it.isEmpty() }) return
            val minimum = domains.map { domain -> Array(4) { n -> domain.minOf { it.nutrition.values[n] } } }
            val maximum = domains.map { domain -> Array(4) { n -> domain.maxOf { it.nutrition.values[n] } } }
            val low = Array(7) { Array(4) { BigDecimal.ZERO } }
            val high = Array(7) { Array(4) { BigDecimal.ZERO } }
            fun bounds(i: Int, add: Boolean) {
                val day = slots[i].day
                for (n in 0..3) {
                    low[day][n] = if (add) low[day][n]+minimum[i][n] else low[day][n]-minimum[i][n]
                    high[day][n] = if (add) high[day][n]+maximum[i][n] else high[day][n]-maximum[i][n]
                }
            }
            slots.indices.forEach { bounds(it,true) }
            fun possible(day: Int, total: Nutrition): Boolean {
                for (n in 0..3) {
                    val target = input.days[day].targets[n]
                    val value = total.values[n]
                    if (target.high != null && value+low[day][n] > target.high ||
                        target.low != null && value+high[day][n] < target.low) return false
                }
                return true
            }
            fun compatible(row: Allocation): Boolean {
                val card = row.candidate
                val pattern = groups[card.recipeId] ?: return true
                if (pattern.first().candidate.digest != card.digest) return false
                val first = minOf(row.slot.day,pattern.minOf { it.slot.day })
                val last = maxOf(row.slot.day,pattern.maxOf { it.slot.day })
                return first==last || card.policy?.permits(input.days[first].date,input.days[last].date,input)==true
            }

            // Restrict computation to each slot's previously unassigned siblings. Removing choices
            // from other days can only tighten these optimistic bounds, so this never prunes a viable menu.
            fun visit(depth: Int) {
                if (stop() || visited >= maxStates) return
                if (depth == slots.size) {
                    val menu = Menu(groups.values.map { CookPattern(it.first().candidate,it.toList()) })
                    if (PlanValidator.valid(input,menu)) best.add(CandidateRanking.score(input,menu) to menu)
                    else cut("VALIDATION")
                    return
                }
                var selected = -1
                var size = Int.MAX_VALUE
                for (i in slots.indices) {
                    if (assigned[i]!=null) continue
                    val day = slots[i].day
                    bounds(i,false)
                    var available = 0
                    for (row in domains[i]) {
                        if (compatible(row) && possible(day,totals[day]+row.nutrition) && ++available >= size) break
                    }
                    bounds(i,true)
                    if (available==0) { cut("EMPTY_DOMAIN"); return }
                    if (available<size) { size=available; selected=i }
                }
                val day = slots[selected].day
                val previous = totals[day]
                bounds(selected,false)
                // Grow one lazy cook pattern per recipe. No cartesian product of subsets is materialized.
                val desired = input.batch.reuse
                val reuse = depth - groups.size < desired*(depth+1)
                val ordered = domains[selected].sortedBy { (it.candidate.recipeId in groups) != reuse }
                for (row in ordered) {
                    if (stop() || visited>=maxStates) break
                    visited++
                    if (!compatible(row)) { cut("PATTERN"); continue }
                    val total = previous + row.nutrition
                    if (!possible(day,total)) { cut("TARGET"); continue }
                    val id = row.candidate.recipeId
                    val pattern = groups.getOrPut(id) { mutableListOf() }
                    pattern.add(row)
                    assigned[selected] = row
                    totals[day] = total
                    val odd = groups.values.filter { rows -> rows.sumOf { it.halves }%2 != 0 }
                    if (odd.size<=slots.size-depth-1 && odd.all { rows ->
                            val digest = rows.first().candidate.digest
                            slots.indices.any { i -> assigned[i]==null && domains[i].any {
                                it.candidate.digest==digest && it.halves%2!=0 && compatible(it)
                            } }
                        }) visit(depth+1)
                    else cut("PARITY")
                    totals[day] = previous
                    assigned[selected] = null
                    pattern.removeAt(pattern.lastIndex)
                    if (pattern.isEmpty()) groups.remove(id)
                }
                bounds(selected,true)
            }
            visit(0)
        }

        val expand = ranked.any { it.size>budget.initialWidth } && budget.initialWidth<budget.maxWidth
        searchWidth(budget.initialWidth,if (expand) maxOf(1,budget.states/4) else budget.states)
        if (expand && best.isEmpty() && !stop()) searchWidth(budget.maxWidth,budget.states)
        val incomplete = limited || shortened || truncated || best.size >= budget.solutions
        val error = when {
            best.isNotEmpty() -> null
            incomplete -> "SEARCH_BUDGET_EXHAUSTED"
            else -> "TARGETS_NOT_REACHED"
        }
        return SearchResult(best.sortedBy { it.first }.map { it.second },error,visited,incomplete,pruned.toMap())
    }

    private data class Ranked(val rows: List<Allocation>, val cost: Double, val tie: Long)
    companion object { const val VERSION = "weekly-1" }
}
