package com.cookie.meal_planner.domain

import java.math.BigInteger
import java.math.RoundingMode
import java.time.LocalDate
import java.util.UUID

/** Canonical ratio. A source numerator may be decimal and different batches need unrelated denominators. */
class Fraction private constructor(val numerator: BigInteger, val denominator: BigInteger) {
    companion object {
        private fun reduce(n: BigInteger, d: BigInteger): Fraction {
            require(n.signum()>0 && d.signum()>0)
            val gcd=n.gcd(d)
            return Fraction(n/gcd,d/gcd)
        }

        fun of(numerator: String, denominator: Int): Fraction {
            val value=numerator.toBigDecimal()
            require(value.scale() in -32..32)
            val scaled=value.setScale(maxOf(0,value.scale()))
            return reduce(scaled.unscaledValue(),denominator.toBigInteger()*BigInteger.TEN.pow(scaled.scale()))
        }
    }

    operator fun plus(other: Fraction) =
        reduce(numerator*other.denominator+other.numerator*denominator,denominator*other.denominator)

    fun display(): String = numerator.toBigDecimal().divide(denominator.toBigDecimal(),6,RoundingMode.HALF_UP)
        .stripTrailingZeros().toPlainString()
}

data class IngredientKey(val id:UUID, val state:String, val unit:String)
data class IngredientSource(
    val plan: UUID, val cook: UUID, val group: UUID, val line: UUID,
    val key: IngredientKey, val name: String, val quantity: Fraction,
)
data class IngredientSum(val key: IngredientKey, val total: Fraction, val sources: List<IngredientSource>)
data class PurchaseAssignment(val date:LocalDate, val cook:UUID, val status:String)

object PurchaseSelection {
    fun choose(rows: List<PurchaseAssignment>, from: LocalDate, to: LocalDate,
               excluded: Set<UUID>, includedStarted: Set<UUID>): Set<UUID> {
        require(from<=to && excluded.intersect(includedStarted).isEmpty())
        val all=rows.filter { it.date in from..to }.associate { it.cook to it.status }
        require(all.keys.containsAll(excluded) && includedStarted.all { all[it] in setOf("IN_PROGRESS","COMPLETED") })
        return (all.filterValues { it=="PLANNED" }.keys + includedStarted) - excluded
    }

    fun aggregate(lines: List<IngredientSource>): List<IngredientSum> = lines.groupBy { it.key }.map { (key,rows) ->
        IngredientSum(key, rows.map { it.quantity }.reduce(Fraction::plus), rows)
    }
}
