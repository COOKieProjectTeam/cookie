package com.cookie.meal_planner.transport

import com.cookie.meal_planner.MealPlannerFailure
import com.cookie.meal_planner.generated.model.MealPlan
import com.cookie.meal_planner.generated.model.RecipeNutrition
import com.cookie.meal_planner.domain.DayRecalculation
import com.cookie.meal_planner.domain.OutputUnit
import com.cookie.meal_planner.integration.*
import com.cookie.meal_planner.persistence.*
import com.cookie.meal_planner.security.*
import tools.jackson.databind.ObjectMapper
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import java.time.Clock
import java.util.UUID

/** Advisory display only. Every new use has its own check against the owning services. */
@Component
@ConditionalOnProperty(name=["cookie.meal-planner.mode"],havingValue="api",matchIfMissing=true)
internal class PlanAvailability(
    private val access:PlanningAccess, private val plans:PlanRepository, private val repo:PlanChangeRepository,
    private val sources:PlanningSources, private val db:MealPlannerDatabase, private val clock: Clock,
    private val mapper: ObjectMapper,
) {
    // The full digest fences writes. Display freshness ignores only normal passage of time.
    private fun PlannerContext.sameInputs(other: PlannerContext): Boolean =
        user.profileVersion==other.user.profileVersion && preferences==other.preferences && safety==other.safety &&
            user.dietPreferences==other.user.dietPreferences && calendar.nextTimezone==other.calendar.nextTimezone &&
            days.zip(other.days).all { (a,b) ->
                (a.calendarState.value=="TRAVEL_SKIPPED")== (b.calendarState.value=="TRAVEL_SKIPPED") &&
                    a.copy(calendarState=b.calendarState)==b
            }

    fun read(a:Access,id:UUID):MealPlan {
        val (plan,state,original)=access.transact(a) {
            val plan=plans.plan(a.period,id)
            val state=repo.load(a,id,plan.week.revision)
            val original=db.jdbc.queryForList("""SELECT context::text FROM generation_inputs
                WHERE account_id=? AND job_id=? AND fencing_token=?""",String::class.java,
                a.account,state.job.id,state.job.fence).singleOrNull()?.let { mapper.readValue(it,PlannerContext::class.java) }
            Triple(plan,state,original)
        }
        val entries=state.items.associateBy { it.id }
        val slots=plan.days.flatMap { it.items }.associateBy { it.planItemId }
        val groups=state.items.groupBy { it.cook }
        val estimates=plan.copy(preferences=original?.preferences,days=plan.days.map { day -> day.copy(items=day.items.map { item ->
            val entry=entries.getValue(item.planItemId)
            if(entry.actual==null) item else {
                val n=entry.estimate().values.map { it.toPlainString() }
                item.copy(nutrition=RecipeNutrition(n[0],n[1],n[2],n[3],n[4]))
            }
        }) })
        val checked=try {
            val context=sources.context(a.period,state.job.duty,a.jwt)
            val week=context.week()
            val pins=PinChecks(sources).check(a,state,state.items.distinctBy { it.cook })
            val cooks=plan.cooks.associateBy { it.plannedCookId }
            val unsafeCooks=mutableSetOf<UUID>()
            val blocked=state.items.filter { row ->
                val cook=cooks.getValue(row.cook)
                val date=state.days[row.day].date
                val unsafe=row.completed?.let { !week.usableAt(it,date,row.card.policy) }==true
                if (unsafe) unsafeCooks.add(row.cook)
                unsafe || pins[row.cook]!=true || !row.card.eligible(week,true) || cook.status=="CANCELLED" ||
                    cook.shortfall?.toBigDecimal()?.signum()==1
            }.map { it.id }.toSet()
            val freshness=when {
                blocked.isNotEmpty() -> "REQUIRES_REVIEW"
                original?.sameInputs(context)!=true -> "INPUT_CHANGED"
                else -> "CURRENT"
            }
            val suggestions=mutableMapOf<UUID,String>()
            val today=context.calendar.openDay
            val now=clock.instant()
            val batches=plan.cooks.map { cook ->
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
            val currentDays=context.days.associateBy { it.localDate }
            estimates.copy(cooks=batches,freshness=freshness,days=estimates.days.map { day ->
                day.copy(cheatDay=currentDays.getValue(day.date).cheatDay,items=day.items.map {
                it.copy(availability=if(it.planItemId in blocked) "BLOCKED" else "AVAILABLE",
                    suggestedServingCount=suggestions[it.planItemId])
            }) })
        } catch (_: MealPlannerFailure) { estimates }
        return access.transact(a) {
            repo.version(a.account,id,state.revision)
            checked
        }
    }
}
