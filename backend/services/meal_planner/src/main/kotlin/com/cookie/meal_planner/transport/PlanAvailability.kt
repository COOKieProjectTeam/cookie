package com.cookie.meal_planner.transport

import com.cookie.meal_planner.MealPlannerFailure
import com.cookie.meal_planner.generated.model.MealPlan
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
    // User also advances planningRevision for a cheat-day flag. Compare actual menu inputs
    // for display, keeping the complete context digest for writes.
    private fun PlannerContext.sameInputs(other: PlannerContext): Boolean =
        user.profileVersion==other.user.profileVersion && preferences==other.preferences &&
            safety.copy(planningRevision=other.planningRevision)==other.safety &&
            user.dietPreferences==other.user.dietPreferences && calendar.nextTimezone==other.calendar.nextTimezone &&
            days.zip(other.days).all { (a,b) ->
                a.localDate==b.localDate && a.travelSkipped==b.travelSkipped && a.targets==b.targets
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
        val estimates=plan.copy(preferences=original?.preferences,days=plan.days.withEstimates(state.items.associateBy { it.id }))
        val context=try { sources.context(a.period,state.job.duty,a.jwt) } catch (_: MealPlannerFailure) { null }
        val checked=if (context==null) estimates else try {
            val pins=PinChecks(sources).check(a,state,state.items.distinctBy { it.cook })
            val view=PlanPresentation(context,pins).project(estimates.days,plan.cooks,state.items,clock.instant())
            val freshness=when {
                view.blocked -> "REQUIRES_REVIEW"
                original?.sameInputs(context)!=true -> "INPUT_CHANGED"
                else -> "CURRENT"
            }
            estimates.copy(cooks=view.cooks,freshness=freshness,days=view.days)
        } catch (_: MealPlannerFailure) {
            estimates.copy(days=context.presentDays(estimates.days))
        }
        return access.transact(a) {
            repo.version(a.account,id,state.revision)
            checked
        }
    }
}

/** Check surviving assignments, including neighbours. Only a changed cook can veto the edit. */
internal fun PlanningSources.forChange(a:Access,state:CurrentPlan,edit:Edit,digest:String):PlanPresentation {
    val rows=edit.resultingItems(state).distinctBy { it.cook }
    val pins=PinChecks(this).check(a,state,rows)
    if (rows.any { it.cook in edit.cooks && pins[it.cook]!=true }) conflict("RECIPE_REVOKED")
    val context=context(a.period,state.job.duty,a.jwt)
    if(context.contextDigest!=digest) conflict("INPUT_CHANGED")
    return PlanPresentation(context,pins)
}
