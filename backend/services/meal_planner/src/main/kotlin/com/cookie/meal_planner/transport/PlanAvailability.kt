package com.cookie.meal_planner.transport

import com.cookie.meal_planner.MealPlannerFailure
import com.cookie.meal_planner.generated.model.MealPlan
import com.cookie.meal_planner.generated.model.PlannerWeek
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
    private val nutrition:com.cookie.meal_planner.application.NutritionPlanningPort?,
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
                a.localDate==b.localDate && a.travelSkipped==b.travelSkipped &&
                    (b.closed || targetsFor(a)==other.targetsFor(b))
            }

    private data class Snapshot(val menu:MealPlan,val state:CurrentPlan,val original:PlannerContext?)

    fun read(a:Access,weeks:List<PlannerWeek>):List<MealPlan> {
        readRange(a,weeks)?.let { return it }
        val refreshed=access.authenticate()
        if (refreshed.period!=a.period) conflict("INPUT_CHANGED")
        return readRange(refreshed,weeks) ?: conflict("INPUT_CHANGED")
    }

    // Moving a marker across weeks changes only the account-wide User revision.
    // Stop at the first mismatch. Recipe checks run once, after User snapshots agree.
    private fun readRange(a:Access,weeks:List<PlannerWeek>):List<MealPlan>? {
        var overrideRevision:Long?=null
        val inputs=weeks.map { week ->
            val snapshot=load(a,week.planId)
            val context=try {
                sources.context(a.period,snapshot.state.job.duty,a.jwt)
            } catch (failure:MealPlannerFailure) {
                if (weeks.size>1) throw failure
                return listOf(verified(a,listOf(snapshot)).single().menu)
            }
            if (overrideRevision!=null && context.user.overrideRevision!=overrideRevision) return null
            overrideRevision=context.user.overrideRevision
            snapshot to context
        }
        val snapshots=verified(a,inputs.map { it.first })
        return inputs.mapIndexed { i,(_,context) -> present(a,snapshots[i],context) }
    }

    /** Read links for the entire batch before computing shortfall suggestions, including
     * meals outside the calendar slice. One request covers all returned weeks. */
    private fun verified(a:Access,snapshots:List<Snapshot>):List<Snapshot> {
        val provider=nutrition ?: return snapshots
        val ids=snapshots.flatMap { it.state.items }.map { it.id }
        if (ids.isEmpty()) return snapshots
        val fresh=provider.day(a.account,snapshots.first().state.days.first().date,ids,a.jwt)
        return snapshots.map { snapshot ->
            val days=snapshot.menu.days.map { day -> day.copy(items=day.items.map { item ->
                if(fresh==null) item.copy(completion="UNKNOWN",confirmedLinkCount=null)
                else {
                    val count=fresh.linkedCounts[item.planItemId] ?: 0
                    val status=when {
                        count>0 -> "EATEN"
                        snapshot.state.find(item.planItemId).skipped -> "SKIPPED"
                        else -> "PLANNED"
                    }
                    item.copy(completion=status,confirmedLinkCount=count,completionVerified=true)
                }
            }) }
            snapshot.copy(menu=snapshot.menu.copy(days=days))
        }
    }

    private fun load(a:Access,id:UUID):Snapshot {
        val (plan,state,original)=access.transact(a) {
            val plan=plans.plan(a.period,id)
            val state=repo.load(a,id,plan.week.revision)
            val original=db.jdbc.queryForList("""SELECT context::text FROM generation_inputs
                WHERE account_id=? AND job_id=? AND fencing_token=?""",String::class.java,
                a.account,state.job.id,state.job.fence).singleOrNull()?.let { mapper.readValue(it,PlannerContext::class.java) }
            Triple(plan,state,original)
        }
        val estimates=plan.copy(preferences=original?.preferences,days=plan.days.withEstimates(state.items.associateBy { it.id }))
        return Snapshot(estimates,state,original)
    }

    private fun present(a:Access,snapshot:Snapshot,context:PlannerContext):MealPlan {
        val (estimates,state,original)=snapshot
        access.transact(a) { repo.version(a.account,state.plan,state.revision) }
        return try {
            val pins=PinChecks(sources).check(a,state,state.items.distinctBy { it.cook })
            val view=PlanPresentation(context,pins).project(estimates.days,estimates.cooks,state.items,clock.instant())
            val freshness=when {
                view.blocked -> "REQUIRES_REVIEW"
                original?.sameInputs(context)!=true -> "INPUT_CHANGED"
                else -> "CURRENT"
            }
            estimates.copy(cooks=view.cooks,freshness=freshness,days=view.days)
        } catch (_: MealPlannerFailure) {
            estimates.copy(days=context.presentDays(estimates.days))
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
