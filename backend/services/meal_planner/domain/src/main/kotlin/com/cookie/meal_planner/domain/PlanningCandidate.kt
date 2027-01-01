package com.cookie.meal_planner.domain

import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

enum class Meal(val weight: Int) { BREAKFAST(25), LUNCH(35), DINNER(30), SNACK(10) }
enum class BatchPreference(val reuse: Double) { FRESH(0.0), SOMETIMES(0.25), BATCH(0.5) }
enum class Difficulty { EASY, MEDIUM, HARD }
enum class OutputUnit { PIECE, SERVING }

data class Nutrition(
    val calories: BigDecimal, val proteinG: BigDecimal, val fatG: BigDecimal,
    val carbsG: BigDecimal, val fiberG: BigDecimal,
) {
    val values = listOf(calories, proteinG, fatG, carbsG, fiberG)
    init { require(values.all { it.signum() >= 0 }) }
    operator fun plus(other: Nutrition) = Nutrition(calories + other.calories, proteinG + other.proteinG,
        fatG + other.fatG, carbsG + other.carbsG, fiberG + other.fiberG)
    companion object {
        val ZERO = Nutrition(BigDecimal.ZERO,BigDecimal.ZERO,BigDecimal.ZERO,BigDecimal.ZERO,BigDecimal.ZERO)
    }
}

data class Target(val low: BigDecimal?, val high: BigDecimal?, val center: BigDecimal? = null) {
    init {
        require(low != null || high != null || (center != null && center.signum() > 0))
        require(low == null || low.signum() >= 0)
        require(high == null || high.signum() >= 0)
        require(low == null || high == null || low <= high)
        require(center == null || contains(center))
    }
    fun contains(value: BigDecimal) = (low == null || low <= value) && (high == null || high >= value)
    fun deviation(value: BigDecimal): Double {
        val middle = center ?: return 0.0
        // Point goals guide ranking only. They never imply a pass/fail interval.
        if (low == null && high == null) {
            val delta = (value - middle).abs().toDouble()
            return delta / (middle.toDouble() + delta)
        }
        val width = if (value < middle) middle - (low ?: middle) else (high ?: middle) - middle
        if (width.signum()==0) return if (value.compareTo(middle)==0) 0.0 else 1.0
        return ((value-middle).abs().toDouble() / width.toDouble()).coerceIn(0.0,1.0)
    }
}

data class GoalDay(
    val date: LocalDate, val targets: List<Target>, val fiberMinimum: BigDecimal? = null,
    val skip: Boolean = false, val fixed: Nutrition = Nutrition.ZERO, val filled: Set<Meal> = emptySet(),
    val manualOnly: Boolean = false,
) {
    init { require(if (manualOnly) !skip && targets.isEmpty() else skip || targets.size == 4) }
    fun accepts(total: Nutrition) = skip || targets.indices.all { targets[it].contains(total.values[it]) }
}

data class Distribution(
    val hours: Int, val storage: String, val conditions: List<String>, val reviewed: Boolean,
) {
    fun permits(first: LocalDate, last: LocalDate, input: WeekInput): Boolean {
        if (first == last) return true
        return permits(input.start(first),input.end(last),input)
    }

    fun permits(from: Instant, until: Instant, input: WeekInput): Boolean {
        if (!reviewed || hours <= 0 || storage !in input.storage || conditions.isEmpty() || conditions.any(String::isBlank))
            return false
        val elapsed = Duration.between(from,until)
        return !elapsed.isNegative && !elapsed.isZero && elapsed <= Duration.ofHours(hours.toLong())
    }
}

data class Candidate(
    val recipeId: UUID, val version: Long, val digest: String, val review: String,
    val meals: Set<Meal>, val nutrition: Map<Int,Nutrition>, val unit: OutputUnit, val servingSize: Int,
    val baseServings: Int, val policy: Distribution?, val restrictions: Set<String>,
    val allergens: Set<String>, val ingredients: Set<UUID>, val verified: Boolean,
    val favorite: Boolean = false, val discouraged: Boolean = false, val available: Boolean = true,
    val activeSeconds: Int = 0, val totalSeconds: Int = 0, val difficulty: Difficulty = Difficulty.EASY,
    val styles: Set<String> = emptySet(), val group: String = recipeId.toString(), val mealPrep: Boolean = false,
) {
    init {
        require(version>0 && digest.isNotBlank() && review.isNotBlank() && meals.isNotEmpty())
        require(baseServings in 1..9999 && servingSize in 1..1000000 && (unit!=OutputUnit.SERVING || servingSize==1))
        require(activeSeconds in 0..totalSeconds)
    }
    fun permits(halves: Int) = halves in 1..4 && halves in nutrition &&
        (unit != OutputUnit.PIECE || halves * servingSize % 2 == 0)
    fun amount(halves: Int): BigDecimal {
        require(permits(halves))
        return (halves * servingSize).toBigDecimal().divide(BigDecimal.TWO)
    }
    fun eligible(input: WeekInput, explicit: Boolean = false) =
        verified && available && (explicit || (!discouraged && ingredients.none(input.avoided::contains))) && restrictions.containsAll(input.restrictions) &&
            allergens.none(input.allergies::contains) && ingredients.none(input.excluded::contains)
}

data class OpenWindow(val day: LocalDate, val zone: ZoneId, val openedAt: Instant, val closesAt: Instant)

data class WeekInput(
    val zone: ZoneId, val days: List<GoalDay>, val template: List<Meal>,
    val restrictions: Set<String> = emptySet(), val allergies: Set<String> = emptySet(),
    val excluded: Set<UUID> = emptySet(), val styles: Set<String> = emptySet(),
    val batch: BatchPreference = BatchPreference.SOMETIMES, val difficulty: Difficulty? = null,
    val weekdayMinutes: Int? = null, val weekendMinutes: Int? = null,
    val storage: Set<String> = setOf("REFRIGERATED","FROZEN","AMBIENT"),
    val open: OpenWindow? = null,
    val avoided: Set<UUID> = emptySet(),
) {
    init {
        require(days.size==7 && days.indices.all { days[it].date == days.first().date.plusDays(it.toLong()) })
        require(template.size in 2..4 && template.distinct()==template && days.all { template.containsAll(it.filled) })
    }
    fun start(day: LocalDate): Instant {
        val window=open
        if (window==null) return day.atStartOfDay(zone).toInstant()
        if (day==window.day) return window.openedAt
        if (day<window.day) return day.atStartOfDay(window.zone).toInstant()
        return maxOf(window.closesAt,day.atStartOfDay(zone).toInstant())
    }
    fun end(day: LocalDate): Instant = if(open!=null && day==open.day) open.closesAt
        else day.plusDays(1).atStartOfDay(if(open!=null && day<open.day) open.zone else zone).toInstant()

    /** Actual completion and a possible start now use elapsed time, not the solver's midnight estimate. */
    fun usableAt(completed: Instant, day: LocalDate, policy: Distribution?): Boolean {
        val end=end(day)
        if (completed>=end) return false
        return completed>=start(day) || policy?.permits(completed,end,this)==true
    }

    val slots = days.indices.flatMap { day ->
        if (days[day].skip) emptyList() else template.filterNot(days[day].filled::contains).map { Slot(day,it) }
    }
    val totalWeight = template.sumOf { it.weight }
    fun minutes(day: Int) = if (days[day].date.dayOfWeek.value >= 6) weekendMinutes else weekdayMinutes
}

data class Slot(val day: Int, val meal: Meal)
data class Allocation(val slot: Slot, val candidate: Candidate, val halves: Int) {
    val nutrition get() = candidate.nutrition.getValue(halves)
}

data class CookPattern(val candidate: Candidate, val allocations: List<Allocation>) {
    val requestedServings: Int get() = allocations.sumOf { it.halves }.toBigDecimal()
        .divide(BigDecimal.TWO).intValueExact().also { require(it in 1..9999) }
    val expectedYield get() = requestedServings.toLong() * candidate.servingSize
}

data class Menu(val cooks: List<CookPattern>) {
    val allocations = cooks.flatMap { it.allocations }
}
