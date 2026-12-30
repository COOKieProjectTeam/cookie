package com.cookie.meal_planner.domain

import java.math.BigDecimal
import java.util.UUID

/** Null predecessor represents a separate new batch. */
data class ServingChange(val previous: UUID?,val slot: Slot,val card: Candidate,val halves: Int)
data class BatchChange(val ordered: Int,val releasedHalves: Int,val replaceCook: Boolean)

object PlanChanges {
    fun halves(count: String, maximum: Int = 4) = try {
        require(count.matches(Regex("[0-9]{1,4}([.][0-9]{1,8})?")))
        (count.toBigDecimal()*BigDecimal.TWO).intValueExact().also { require(it in 1..maximum) }
    } catch (e: ArithmeticException) { throw IllegalArgumentException("Invalid serving count") }

    fun batchCorrection(started:Boolean, portions:List<Int>) = when {
        started -> "YIELD_EXCEEDED"
        portions.sum()>19998 -> "BATCH_SIZE_EXCEEDED"
        else -> "FRACTIONAL_REMAINDER"
    }

    fun batch(original: Int, started: Boolean, portions: List<Int>): BatchChange? {
        require(original in 1..9999 && portions.all { it in 1..19998 })
        val sum=portions.sum()
        if (started) return if (sum<=original*2) BatchChange(original,original*2-sum,false) else null
        if (sum%2!=0 || sum>19998) return null
        return BatchChange(sum/2,0,sum!=original*2)
    }

    fun distribution(rows: List<ServingChange>,input: WeekInput,completed: java.time.Instant?=null): Boolean {
        if (rows.isEmpty()) return true
        val card=rows.first().card
        if (rows.any { it.card!=card || it.slot.meal !in card.meals || !card.permits(it.halves) }) return false
        val dates=rows.map { input.days[it.slot.day].date }
        if (completed!=null) return dates.all { input.usableAt(completed,it,card.policy) }
        return dates.min()==dates.max() || card.policy?.permits(dates.min(),dates.max(),input)==true
    }

    fun shuffle(ordered: List<UUID>,recent: Set<UUID>,seed: Long): UUID? {
        val options=ordered.distinct().filterNot(recent::contains).ifEmpty { ordered.distinct() }.take(5)
        return if (options.isEmpty()) null else options[java.util.Random(seed).nextInt(options.size)]
    }
}
