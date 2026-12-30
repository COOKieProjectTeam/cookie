package com.cookie.recipe.domain

import java.math.BigDecimal

data class PortionMeasure(val unit: String, val unitsPerServing: String, val inputStep: String)
data class PlanningRange(val min: String, val max: String, val step: String)

private val units = setOf("SERVING", "PIECE", "G", "ML", "SLICE", "PLATE", "LADLE", "GLASS", "SPOON")

private fun positive(value: String): BigDecimal {
    require(value.substringAfter('.', "").length <= 6)
    return decimal(value, true)
}

private fun BigDecimal.exactQuotient(divisor: BigDecimal, maximum: Int): Int {
    val (quotient, remainder) = divideAndRemainder(divisor)
    require(remainder.signum() == 0 && quotient.signum() >= 0 && quotient <= maximum.toBigDecimal())
    return quotient.intValueExact()
}

data class PortionPolicy(
    val version: Int,
    val primaryUnit: String,
    val defaultAmount: String,
    val measures: List<PortionMeasure>,
    val planning: PlanningRange,
) {
    /** Planner keys count half servings. Reject lossy grids before review, never round a point. */
    fun planningHalves(serving: Output): List<Int> {
        require(version == 1 && measures.size in 1..units.size)
        val byUnit = measures.associateBy { it.unit }
        require(byUnit.size == measures.size && units.containsAll(byUnit.keys))
        for (measure in measures) {
            val equivalent = positive(measure.unitsPerServing)
            positive(measure.inputStep)
            if (measure.unit == "SERVING") require(equivalent.compareTo(BigDecimal.ONE) == 0)
        }
        if (serving.unit == "PIECE") {
            val pieces = requireNotNull(byUnit["PIECE"])
            require(positive(pieces.unitsPerServing).compareTo(serving.amount()) == 0)
        }

        val primary = requireNotNull(byUnit[primaryUnit])
        val input = positive(primary.inputStep)
        val perServing = positive(primary.unitsPerServing)
        require(positive(defaultAmount).remainder(input).signum() == 0)
        val start = positive(planning.min)
        val end = positive(planning.max)
        val step = positive(planning.step)
        val intervals = (end - start).exactQuotient(step, 31)
        return (0..intervals).map { index ->
            val amount = start + step * index.toBigDecimal()
            require(amount.remainder(input).signum() == 0)
            val halves = (amount * BigDecimal.TWO).exactQuotient(perServing, 19998)
            if (serving.unit == "PIECE") {
                require((serving.amount() * halves.toBigDecimal()).remainder(BigDecimal.TWO).signum() == 0)
            }
            halves
        }
    }
}
