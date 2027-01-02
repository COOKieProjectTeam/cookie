package com.cookie.meal_planner.persistence

import com.cookie.meal_planner.domain.DayRecalculation
import com.cookie.meal_planner.domain.OutputUnit
import com.cookie.meal_planner.generated.model.MealPlanDay
import com.cookie.meal_planner.generated.model.MealPlanItem
import com.cookie.meal_planner.generated.model.PlannedCook
import com.cookie.meal_planner.generated.model.RecipeNutrition
import com.cookie.meal_planner.integration.*
import java.time.Instant
import java.util.UUID

internal data class PresentedPlan(val days:List<MealPlanDay>,val cooks:List<PlannedCook>,val blocked:Boolean)

internal fun List<MealPlanDay>.withEstimates(entries:Map<UUID,Entry>) = map { day ->
    day.copy(items=day.items.map { item ->
        val entry=entries.getValue(item.planItemId)
        if(entry.actual==null) item else {
            val n=entry.estimate().values.map { it.toPlainString() }
            item.copy(nutrition=RecipeNutrition(n[0],n[1],n[2],n[3],n[4]))
        }
    })
}

/** The live User flag is independent of Recipe availability and of the published menu. */
internal fun PlannerContext.presentDays(cards:List<MealPlanDay>, item:(MealPlanItem)->MealPlanItem={ it }):List<MealPlanDay> {
    val currentDays=days.associateBy { it.localDate }
    return cards.map { day -> day.copy(cheatDay=currentDays.getValue(day.date).cheatDay,items=day.items.map(item)) }
}

/** Immutable checks obtained before locking. Calendar and receipts use the same local projection. */
internal class PlanPresentation(private val context:PlannerContext, private val pins:Map<UUID,Boolean>) {
    fun project(days:List<MealPlanDay>,cooks:List<PlannedCook>,entries:List<Entry>,now:Instant):PresentedPlan {
        val week=context.week(requireGoals = false)
        val slots=days.flatMap { it.items }.associateBy { it.planItemId }
        val groups=entries.groupBy { it.cook }
        val byCook=cooks.associateBy { it.plannedCookId }
        val unsafeCooks=mutableSetOf<UUID>()
        val blocked=entries.filter { row ->
            val cook=byCook.getValue(row.cook)
            val date=week.days[row.day].date
            val unsafe=row.completed?.let { !week.usableAt(it,date,row.card.policy) }==true
            if (unsafe) unsafeCooks.add(row.cook)
            unsafe || pins[row.cook]!=true || !row.card.eligible(week,true) || cook.status=="CANCELLED" ||
                cook.shortfall?.toBigDecimal()?.signum()==1
        }.map { it.id }.toSet()
        val suggestions=mutableMapOf<UUID,String>()
        val today=context.calendar.openDay
        val batches=cooks.map { cook ->
            val rows=groups[cook.plannedCookId].orEmpty()
            if(rows.isEmpty()) return@map cook
            val card=rows.first().card
            if (cook.plannedCookId !in unsafeCooks && cook.shortfall?.toBigDecimal()?.signum()==1 && pins[cook.plannedCookId]==true && card.eligible(week,true)) {
                val protected=rows.indices.filter { i ->
                    val item=slots.getValue(rows[i].id)
                    week.days[rows[i].day].date<today || item.completion=="PENDING" || (item.confirmedLinkCount ?: 0)>0
                }.toSet()
                val sizes=DayRecalculation.fit(rows.map { it.halves },card.servingSize,
                    requireNotNull(cook.actualYield).toBigDecimal(),protected,card.unit==OutputUnit.PIECE)
                sizes?.forEachIndexed { i,h ->
                    if(h!=rows[i].halves && card.permits(h))
                        suggestions[rows[i].id]=h.toBigDecimal().divide(java.math.BigDecimal.TWO).toPlainString()
                }
            }
            val last=rows.maxOf { week.days[it.day].date }
            val warn=cook.status in setOf("PLANNED","IN_PROGRESS") && today<last &&
                !week.usableAt(now,last,card.policy)
            cook.copy(storageWarning=warn)
        }
        val cards=context.presentDays(days) {
            it.copy(availability=if(it.planItemId in blocked) "BLOCKED" else "AVAILABLE",
                suggestedServingCount=suggestions[it.planItemId])
        }
        return PresentedPlan(cards,batches,blocked.isNotEmpty())
    }
}
