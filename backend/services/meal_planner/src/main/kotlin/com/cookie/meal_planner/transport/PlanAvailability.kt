package com.cookie.meal_planner.transport

import com.cookie.meal_planner.MealPlannerFailure
import com.cookie.meal_planner.generated.model.MealPlan
import com.cookie.meal_planner.integration.*
import com.cookie.meal_planner.persistence.*
import com.cookie.meal_planner.security.*
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import java.time.Duration
import java.util.UUID

/** Advisory display only. Every new use has its own check against the owning services. */
@Component
@ConditionalOnProperty(name=["cookie.meal-planner.mode"],havingValue="api",matchIfMissing=true)
internal class PlanAvailability(
    private val access:PlanningAccess, private val plans:PlanRepository, private val repo:PlanChangeRepository,
    private val sources:PlanningSources, private val db:MealPlannerDatabase,
) {
    fun read(a:Access,id:UUID):MealPlan {
        val (plan,state,digest)=access.transact(a) {
            val plan=plans.plan(a.period,id)
            val state=repo.load(a,id,plan.week.revision)
            val digest=db.jdbc.queryForObject("SELECT context_digest FROM plans WHERE account_id=? AND plan_id=?",
                String::class.java,a.account,id)
            Triple(plan,state,digest)
        }
        val checked=try {
            val context=sources.context(a.period,state.job.duty,a.jwt)
            val week=context.week().constrain(state.settings)
            val pins=PinChecks(sources).check(a,state,state.items.distinctBy { it.cook })
            val cooks=plan.cooks.associateBy { it.plannedCookId }
            val blocked=state.items.filter { row ->
                val cook=cooks.getValue(row.cook)
                val date=state.days[row.day].date
                val unsafe=row.completed?.let { time ->
                    val end=date.plusDays(1).atStartOfDay(week.zone).toInstant()
                    val sameDay=time.atZone(week.zone).toLocalDate()==date
                    !sameDay && (time>=end || row.card.policy?.let {
                        it.storage in week.storage && Duration.between(time,end)<=Duration.ofHours(it.hours.toLong())
                    }!=true)
                } ?: false
                unsafe || pins[row.cook]!=true || !row.card.eligible(week,true) || cook.status=="CANCELLED" ||
                    cook.shortfall?.toBigDecimal()?.signum()==1
            }.map { it.id }.toSet()
            val freshness=when {
                blocked.isNotEmpty() -> "REQUIRES_REVIEW"
                digest!=context.contextDigest -> "INPUT_CHANGED"
                else -> "CURRENT"
            }
            plan.copy(freshness=freshness,days=plan.days.map { day -> day.copy(items=day.items.map {
                it.copy(availability=if(it.planItemId in blocked) "BLOCKED" else "AVAILABLE")
            }) })
        } catch (_: MealPlannerFailure) { plan }
        return access.transact(a) {
            repo.version(a.account,id,state.revision)
            checked
        }
    }
}
