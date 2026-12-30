package com.cookie.meal_planner.transport

import com.cookie.meal_planner.MealPlannerFailure
import com.cookie.meal_planner.domain.*
import com.cookie.meal_planner.generated.api.PurchasesApi
import com.cookie.meal_planner.generated.model.*
import com.cookie.meal_planner.integration.*
import com.cookie.meal_planner.persistence.*
import com.cookie.meal_planner.security.*
import com.cookie.recipe.client.generated.model.RecipePlanningCook
import com.cookie.recipe.client.generated.model.RecipePreview as Composition
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import tools.jackson.databind.ObjectMapper
import java.time.*
import java.util.UUID

private data class PurchaseWeek(
    val state: CurrentPlan, val zone: ZoneId, val snapshots: Map<UUID,Composition>,
)

private fun Fraction.dto()=PurchaseFraction(numerator.toString(),denominator.toString())
private fun ingredients(lines:List<IngredientSource>)=PurchaseSelection.aggregate(lines).map { row ->
    PurchaseIngredient(row.key.id,row.sources.first().name,row.key.state,row.key.unit,row.total.dto(),row.total.display(),
        row.sources.map { PurchaseSource(it.plan,it.cook,it.group,it.line,it.quantity.dto()) })
}

internal class PinChecks(private val sources:PlanningSources) {
    fun check(a:Access,state:CurrentPlan,rows:List<Entry>): Map<UUID,Boolean> {
        val pinned=rows.map { row ->
            RecipePlanningCook(row.card.recipeId,row.card.version,row.card.digest,row.card.review,row.ordered)
        }
        return rows.map { it.cook }.zip(sources.pins(a.period,state.job.duty,a.jwt,pinned)).toMap()
    }
}

@Controller
@ConditionalOnProperty(name=["cookie.meal-planner.mode"],havingValue="api",matchIfMissing=true)
internal class PurchasePreviewController(
    private val access: PlanningAccess, private val repo: PlanChangeRepository,
    private val sources: PlanningSources, private val db: MealPlannerDatabase, private val mapper: ObjectMapper,
): PurchasesApi {
    private val sql get()=db.jdbc

    private fun load(a:Access,input:PurchasePreviewInput):List<PurchaseWeek> {
        val dates=sql.query("""SELECT d.local_date,d.plan_id,c.zone_id,p.revision FROM active_plan_dates d
            JOIN plans p USING(account_id,plan_id) JOIN planning_cycles c USING(account_id,cycle_id)
            WHERE d.account_id=? AND d.local_date BETWEEN ? AND ? ORDER BY d.local_date""",{ rs,_ ->
                rs.getObject(1,LocalDate::class.java) to Triple(rs.getObject(2,UUID::class.java),ZoneId.of(rs.getString(3)),rs.getLong(4))
            },a.account,input.from,input.to).toMap()
        if (input.to.toEpochDay()-input.from.toEpochDay()+1!=dates.size.toLong()) {
            // Bound error size even if the request crosses millions of missing days.
            val absent=generateSequence(input.from) { if(it<input.to) it.plusDays(1) else null }
                .filterNot(dates::containsKey).take(257).toList()
            throw MealPlannerFailure("DATE_RANGE_INCOMPLETE",409,mapOf(
                "unknownDates" to absent.take(256).joinToString(","),"hasMore" to (absent.size>256).toString()))
        }
        val weeks=dates.values.distinctBy { it.first }
        input.planVersions?.let { supplied ->
            val versions=supplied.associate { it.planId to it.revision }
            require(versions.size==supplied.size && versions.values.all { it>0 })
            if(versions!=weeks.associate { it.first to it.third }) conflict("PLAN_VERSION_CONFLICT")
        }
        return weeks.map { (id,zone,revision) ->
            val state=repo.load(a,id,revision)
            val snapshots=sql.query("""SELECT planned_cook_id,snapshot->'composition' FROM planned_cooks
                WHERE account_id=? AND plan_id=? AND status IN ('PLANNED','IN_PROGRESS','COMPLETED')""",
                { rs,_ -> rs.getObject(1,UUID::class.java) to mapper.readValue(rs.getString(2),Composition::class.java) },
                a.account,id).toMap()
            PurchaseWeek(state,zone,snapshots)
        }
    }

    private fun checkReservations(account:UUID,selected:Set<UUID>) {
        if(selected.isNotEmpty() && sql.queryForObject("""SELECT EXISTS(SELECT FROM cook_start_reservations
            WHERE account_id=? AND state='RESERVED' AND planned_cook_id=ANY(?::uuid[]))""",Boolean::class.java,
            account,selected.joinToString(",","{","}"))==true) conflict("COOK_RESERVED")
    }

    override fun getMealPlanIngredients(purchasePreviewInput:PurchasePreviewInput):ResponseEntity<PurchasePreview> {
        val caller=access.authenticate()
        val input=purchasePreviewInput
        require(input.from.year in 1..9999 && input.to.year in 1..9999 && input.from<=input.to)
        val weeks=access.transact(caller) { load(caller,input) }
        val assignments=weeks.flatMap { w -> w.state.items.map {
            PurchaseAssignment(w.state.days[it.day].date,it.cook,it.status)
        } }
        val selected=PurchaseSelection.choose(assignments,input.from,input.to,input.excludedCookIds.orEmpty().toSet(),
            input.includedStartedCookIds.orEmpty().toSet())
        val skip=input.excludedGroups.orEmpty().groupBy({it.plannedCookId},{it.groupId})
        require(selected.containsAll(skip.keys))
        val lines=mutableListOf<IngredientSource>()
        val batches=mutableListOf<PurchaseCook>()
        var profile: com.cookie.user.client.generated.model.CookingRestrictions? = null
        for ((state,_,snapshots) in weeks) {
            val rows=state.items.filter { it.cook in selected }.distinctBy { it.cook }
            if(rows.isEmpty()) continue
            val context=sources.context(caller.period,state.job.duty,caller.jwt)
            // Week digests contain different dates. The underlying safety snapshot must agree.
            if (profile!=null && profile!=context.safety) conflict("INPUT_CHANGED")
            profile=context.safety
            val safety=context.purchaseWeek(input.from,input.to)
            if(rows.any { !it.card.eligible(safety,true) }) conflict("RESTRICTIONS_CHANGED")
            if(PinChecks(sources).check(caller,state,rows).values.any { !it }) conflict("RECIPE_REVOKED")
            for(row in rows) {
                val snapshot=snapshots[row.cook] ?: conflict("RECIPE_UNAVAILABLE")
                if(snapshot.selection!=row.raw.selection || snapshot.requestedServings!=row.ordered ||
                    snapshot.lines.map { it.ingredientId }.toSet()!=row.card.ingredients) conflict("INPUT_CHANGED")
                val excluded=skip[row.cook].orEmpty().toSet()
                require(snapshot.groups.map { it.groupId }.containsAll(excluded))
                val parts=snapshot.lines.filterNot { it.groupId in excluded }.map {
                    IngredientSource(state.plan,row.cook,it.groupId,it.lineId,
                        IngredientKey(it.ingredientId,it.state,it.input.unit.value),it.name,
                        Fraction.of(it.input.numerator,it.input.denominator))
                }
                batches+=PurchaseCook(state.plan,row.cook,row.family,row.ordered,ingredients(parts))
                lines+=parts
            }
        }
        val result=ingredients(lines)
        val refreshed=access.authenticate()
        if(refreshed.account!=caller.account || refreshed.period.revision!=caller.period.revision ||
            refreshed.period.subscriptionPeriodId!=caller.period.subscriptionPeriodId) conflict("INPUT_CHANGED")
        val response=access.transact(refreshed) {
            weeks.forEach { repo.version(caller.account,it.state.plan,it.state.revision) }
            checkReservations(caller.account,selected)
            val until=refreshed.period.validUntil
            val covered=weeks.all { w ->
                until>=minOf(input.to,w.state.days.last().date).plusDays(1).atStartOfDay(w.zone).toInstant()
            }
            PurchasePreview(weeks.map { PurchasePlanVersion(it.state.plan,it.state.revision) },result,batches,until.atOffset(ZoneOffset.UTC),covered,!covered)
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response)
    }
}
