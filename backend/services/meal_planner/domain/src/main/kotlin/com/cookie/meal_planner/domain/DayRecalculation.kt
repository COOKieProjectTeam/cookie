package com.cookie.meal_planner.domain

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID

/** Per-slot alternatives carry absolute usage of a confirmed cook. No implicit change in another day. */
data class DayOption(
    val item:UUID,val recipe:UUID,val cook:UUID?,val digest:String,val halves:Int,val amount:BigDecimal,
    val nutrition:Nutrition,val newCook:Boolean,val replacement:Boolean,val preference:Double,
) {
    init { require(halves in 1..19998 && amount.signum()>0) }
}

data class DayFacts(val revision:Long,val consumed:Nutrition?,val protected:Set<UUID>,val digest:String,
                    val linkedCounts:Map<UUID,Int> = protected.associateWith { 1 })
data class RemainingResult(val selected:List<DayOption>,val exhausted:Boolean)
object DayRecalculation {
    fun energy(total:BigDecimal,quantity:BigDecimal,yield:BigDecimal):BigDecimal {
        require(total.signum()>=0 && quantity.signum()>0 && yield.signum()>0)
        return total.multiply(quantity).divide(yield,3,RoundingMode.HALF_UP)
    }

    /** Offer the latest changes first. Null means no permitted step fits this shortfall. */
    fun fit(halves:List<Int>,size:Int,actual:BigDecimal,protected:Set<Int>,sizes:List<Int>):List<Int>? {
        require(size>0 && halves.all { it in sizes } && actual.signum()>0)
        val result=halves.toMutableList()
        var available=actual*BigDecimal.TWO-result.sumOf { it.toLong()*size }.toBigDecimal()
        for(i in result.indices.reversed()) {
            if(i in protected || available.signum()>=0) continue
            for (next in sizes.sortedDescending()) {
                if (next>=result[i]) continue
                available+=((result[i]-next).toLong()*size).toBigDecimal()
                result[i]=next
                if (available.signum()>=0) break
            }
        }
        return result.takeIf { available.signum()>=0 }
    }

    private data class Score(val cooks:Int,val changes:Int,val distance:Double,val preference:Double):Comparable<Score> {
        override fun compareTo(other:Score)=compareValuesBy(this,other,Score::cooks,Score::changes,Score::distance,Score::preference)
    }

    fun solve(goal:GoalDay,facts:DayFacts,options:List<List<DayOption>>,available:Map<UUID,BigDecimal>,
              budget:Int=100000):RemainingResult? {
        val fixed=facts.consumed ?: return null
        if(goal.skip || options.isEmpty() || options.size>4 || options.any { it.isEmpty() }) return null
        require(budget>0 && options.all { rows -> rows.map { it.item }.distinct().size==1 } &&
            options.map { it.first().item }.distinct().size==options.size)
        val ordered=options.map { rows -> rows.filter { it.item !in facts.protected }
            .sortedWith(compareBy<DayOption> { it.newCook }.thenBy { it.replacement }.thenBy { it.preference }
                .thenBy { it.digest }.thenBy { it.halves }) }
        var best:Score?=null
        var result=emptyList<DayOption>()
        var remaining=budget
        val current=mutableListOf<DayOption>()
        val used=mutableMapOf<UUID,BigDecimal>()
        fun visit(i:Int,total:Nutrition,cooks:Int,replacements:Int,quality:Double) {
            if (goal.targets.indices.any { j -> goal.targets[j].high?.let { total.values[j]>it }==true }) return
            if (best?.let { cooks>it.cooks || cooks==it.cooks && replacements>it.changes }==true) return
            if (i==ordered.size) {
                if(!goal.accepts(total)) return
                val distance=goal.targets.indices.sumOf { j -> goal.targets[j].deviation(total.values[j]) }
                val score=Score(cooks,replacements,distance,quality)
                if (best==null || score<requireNotNull(best)) { result=current.toList(); best=score }
                return
            }
            for (row in ordered[i]) {
                if(remaining--<=0) return
                val id=row.cook
                val before=id?.let { used[it] } ?: BigDecimal.ZERO
                if(id!=null) {
                    if(before+row.amount>(available[id] ?: BigDecimal.ZERO)) continue
                    used[id]=before+row.amount
                }
                current.add(row)
                visit(i+1,total+row.nutrition,cooks+if(row.newCook) 1 else 0,
                    replacements+if(row.replacement) 1 else 0,quality+row.preference)
                current.removeAt(i)
                if (id!=null) used[id]=before
            }
        }
        visit(0,fixed,0,0,0.0)
        return if(best==null && remaining>=0) null else RemainingResult(result,remaining<0)
    }
}
