package com.cookie.meal_planner.persistence

import com.cookie.meal_planner.domain.*
import com.cookie.meal_planner.generated.model.*
import com.cookie.meal_planner.integration.*
import com.cookie.meal_planner.security.Access
import com.cookie.recipe.client.generated.model.RecipeCandidate
import com.cookie.recipe.client.generated.model.RecipePreview as Composition
import org.springframework.stereotype.Repository
import tools.jackson.databind.ObjectMapper
import java.time.LocalDate
import java.util.UUID

internal data class Entry(
    val id: UUID, val day: Int, val position: Int, val meal: Meal, val halves: Int,
    val cook: UUID, val family: UUID, val status: String, val ordered: Int, val raw: PlanningCard,
    val actual: java.math.BigDecimal?=null, val completed: java.time.Instant?=null, val total: RecipeNutrition?=null,
    val skipped: Boolean=false,
) {
    val card get()=raw.domain()
    val serving get()=ServingChange(id,Slot(day,meal),card,halves)
    val started get()=status=="IN_PROGRESS" || status=="COMPLETED"

    fun estimate(size: Int=halves): Nutrition {
        if (actual==null) return card.nutrition.getValue(size)
        val amount=card.amount(size)
        fun scaled(value:String)=DayRecalculation.energy(value.toBigDecimal(),amount,actual)
        return with(requireNotNull(total)) {
            Nutrition(scaled(calories),scaled(proteinG),scaled(fatG),scaled(carbsG),scaled(fiberG))
        }
    }
}

internal data class DayRow(val id: UUID,val date: LocalDate)
internal data class UndoRows(val before: List<Entry>, val after: Set<UUID>)
internal data class CurrentPlan(
    val plan: UUID,val revision: Long,val status: String,val job: Job,val days: List<DayRow>,val items: List<Entry>,
    val publishedTemplate: List<Meal>?, val recent: Map<Pair<UUID,Int>,Set<UUID>>, val undo: UndoRows?,
) {
    fun find(id: UUID?)=items.singleOrNull { it.id==id } ?: missing()
    fun options(row: Entry)=recent[days[row.day].id to row.position].orEmpty()
}

internal data class Edit(
    val before: List<Entry>,val after: List<Entry>,
    val predecessors: Map<UUID,UUID> = emptyMap(), val shuffles: List<Pair<Entry,UUID>> = emptyList(),
) {
    val cooks=(before+after).map { it.cook }.distinct()

    // Same order as entries() so actual-yield corrections favour the same meals in both views.
    fun resultingItems(state:CurrentPlan) = (state.items-before.toSet()+after)
        .sortedWith(compareBy<Entry> { it.day }.thenBy { it.position })
}

@Repository
internal class PlanChangeRepository(
    private val db: MealPlannerDatabase,private val jobs: GenerationJobs,private val mapper: ObjectMapper,
    private val allocations: PlanAllocations,private val plans: PlanRepository,private val clock:java.time.Clock,
) {
    private val sql get()=db.jdbc

    fun version(a: UUID,plan: UUID,revision: Long): String {
        val row=sql.queryForList("""SELECT status,revision FROM plans
            WHERE account_id=? AND plan_id=? AND status<>'ARCHIVED'""",a,plan).singleOrNull() ?: missing()
        if (row["revision"]!=revision) conflict("PLAN_VERSION_CONFLICT")
        return row["status"] as String
    }

    private fun entries(a: UUID,plan: UUID,prior: UUID?=null): List<Entry> =
        sql.query("""SELECT i.*,d.day_index,c.snapshot->'candidate' AS card,
            CASE WHEN f.actual_yield IS NOT NULL THEN c.snapshot#>>'{composition,nutritionTotal}' END AS batch_total,c.status,c.purchase_family_id,c.requested_servings,f.actual_yield,f.completed_at
            FROM plan_items i JOIN planned_cooks c USING(account_id,plan_id,planned_cook_id)
            JOIN plan_days d USING(account_id,plan_id,day_id)
            LEFT JOIN cook_session_facts f USING(account_id,plan_id,planned_cook_id)
            WHERE i.account_id=? AND i.plan_id=? AND ((?::uuid IS NULL AND i.active) OR
                i.plan_item_id IN (SELECT h.before_id FROM plan_item_history h WHERE h.account_id=i.account_id
                AND h.plan_id=i.plan_id AND h.change_id=?)) ORDER BY d.day_index,i.position""", { rs,_ ->
            val card=mapper.readTree(rs.getString("card")) as tools.jackson.databind.node.ObjectNode
            val policy=card.remove("portionPolicy")
            val raw=PlanningCard(mapper.treeToValue(card,RecipeCandidate::class.java),
                policy?.takeUnless { it.isNull }?.let { mapper.treeToValue(it,PlannerPortionPolicy::class.java) })
            Entry(rs.getObject("plan_item_id",UUID::class.java),rs.getInt("day_index"),rs.getInt("position"),
                Meal.valueOf(rs.getString("meal_type")),PlanChanges.halves(rs.getBigDecimal("serving_count").toPlainString(),19998),
                rs.getObject("planned_cook_id",UUID::class.java),rs.getObject("purchase_family_id",UUID::class.java),
                rs.getString("status"),rs.getBigDecimal("requested_servings").intValueExact(),
                raw,
                rs.getBigDecimal("actual_yield"),rs.getTimestamp("completed_at")?.toInstant(),
                rs.getString("batch_total")?.let { mapper.readValue(it,RecipeNutrition::class.java) },rs.getTimestamp("skipped_at")!=null)
        },a,plan,prior,prior)

    fun load(caller: Access,plan: UUID,expected: Long,undoId: UUID?=null): CurrentPlan {
        val a=caller.account
        val status=version(a,plan,expected)
        val days=sql.query("SELECT day_id,local_date FROM plan_days WHERE account_id=? AND plan_id=? ORDER BY day_index",
            { rs,_ -> DayRow(rs.getObject("day_id",UUID::class.java),rs.getObject("local_date",LocalDate::class.java)) },a,plan)
        val (job,template)=sql.query("""SELECT j.*,i.context->'preferences'->'mealTemplate' AS meal_template
            FROM generation_jobs j LEFT JOIN generation_inputs i USING(account_id,job_id,fencing_token)
            WHERE j.account_id=? AND j.result_plan_id=?""", { rs,_ ->
            readJob(rs) to rs.getString("meal_template")?.let { json ->
                mapper.readTree(json).toList().map { Meal.valueOf(it.asString()) }
            }
        },a,plan).singleOrNull() ?: missing()
        val recent=sql.query("SELECT * FROM alternative_history WHERE account_id=? AND plan_id=?", { rs,_ ->
            (rs.getObject("day_id",UUID::class.java) to rs.getInt("position")) to
                (rs.getArray("recipes").array as Array<*>).filterIsInstance<UUID>().toSet()
        },a,plan).toMap()
        val undo=undoId?.let { id ->
            if (sql.queryForList("""SELECT 1 FROM plan_changes WHERE account_id=? AND plan_id=?
                AND change_id=? AND revision=? AND operation<>'UNDO'""",a,plan,id,expected).isEmpty())
                conflict("UNDO_UNAVAILABLE")
            val after=sql.queryForList("""SELECT after_id FROM plan_item_history WHERE account_id=? AND plan_id=?
                AND change_id=? AND after_id IS NOT NULL""",UUID::class.java,a,plan,id).filterNotNull().toSet()
            UndoRows(entries(a,plan,id),after)
        }
        return CurrentPlan(plan,expected,status,job,days,entries(a,plan),template,recent,undo)
    }

    fun skip(a: UUID, state: CurrentPlan, item: Entry): PlanItemSkipResult {
        val status=version(a,state.plan,state.revision)
        if (item.skipped) return PlanItemSkipResult(state.plan,item.id,state.revision,"SKIPPED")
        if (sql.update("""UPDATE plan_items SET skipped_at=clock_timestamp(),version=version+1
            WHERE account_id=? AND plan_id=? AND plan_item_id=? AND active AND skipped_at IS NULL""",
            a,state.plan,item.id)!=1) conflict("PLAN_CHANGED")
        val revision=jobs.revise(a,state.plan,status,"SKIP")
        return PlanItemSkipResult(state.plan,item.id,revision,"SKIPPED")
    }

    /** Build the receipt under the same account lock as the write, using only live slot and cook IDs. */
    fun save(a: UUID,state: CurrentPlan,edit: Edit,kind: String,exact: Map<UUID,Composition>,
             warnings: List<String>,presentation:PlanPresentation): ChangeResult {
        val change=UUID.randomUUID()
        val plan=state.plan
        val status=version(a,plan,state.revision)
        val next=jobs.revise(a,plan,status,kind)
        sql.update("""INSERT INTO plan_changes(account_id,plan_id,change_id,revision,operation)
            VALUES(?,?,?,?,?)""",a,plan,change,next,kind)
        edit.before.forEach { old ->
            if (sql.update("""UPDATE plan_items SET active=false,version=version+1
                WHERE account_id=? AND plan_id=? AND plan_item_id=? AND active""",a,plan,old.id)!=1) conflict("PLAN_CHANGED")
        }
        val current=edit.resultingItems(state)
        val kept=current.mapTo(hashSetOf()) { it.cook }
        edit.before.filter { it.status=="PLANNED" && it.cook !in kept }.distinctBy { it.cook }.forEach { old ->
            val end=if (old.cook in edit.predecessors.values) "SUPERSEDED" else "REMOVED"
            if(sql.update("""UPDATE planned_cooks SET status=?,version=version+1 WHERE account_id=? AND plan_id=?
                AND planned_cook_id=? AND status='PLANNED'""",end,a,plan,old.cook)!=1) conflict("COOK_CHANGED")
        }
        // Preserve the reviewed scale and identities of surviving shared assignments.
        for (old in state.items.distinctBy { it.cook }.filter { it.status=="PLANNED" && it.cook in edit.cooks && it.cook in kept }) {
            val assigned=current.filter { it.cook==old.cook }.sumOf { it.card.amount(it.halves) }
            val released=old.ordered.toBigDecimal()*old.card.servingSize.toBigDecimal()-assigned
            sql.update("""UPDATE planned_cooks SET released_amount=?,version=version+1
                WHERE account_id=? AND planned_cook_id=? AND status='PLANNED' AND released_amount<>?""",
                released,a,old.cook,released)
        }
        for ((cook,details) in exact) {
            val row=edit.after.first { it.cook==cook }
            require(details.requestedServings==row.ordered)
            allocations.cook(a,plan,cook,row.family,row.raw,details)
            edit.predecessors[cook]?.let { previous ->
                sql.update("INSERT INTO planned_cook_lineage VALUES(?,?,?,?,?)",a,plan,previous,cook,kind)
            }
        }
        edit.after.forEach { row ->
            allocations.item(a,plan,state.days[row.day].id,row.id,row.cook,row.raw,row.meal,row.position,row.halves,row.skipped)
        }
        var index=0
        fun history(before: UUID?,successor: UUID?) {
            sql.update("INSERT INTO plan_item_history VALUES(?,?,?,?,?,?)",a,plan,change,index++,before,successor)
        }
        edit.before.forEach { old -> history(old.id,edit.after.singleOrNull { it.position==old.position && it.day==old.day }?.id) }
        edit.after.filter { row -> edit.before.none { it.day==row.day && it.position==row.position } }
            .forEach { history(null,it.id) }
        edit.shuffles.forEach { (slot,recipe) ->
            sql.update("""INSERT INTO alternative_history AS h VALUES(?,?,?,?,ARRAY[?::uuid])
                ON CONFLICT(account_id,plan_id,day_id,position) DO UPDATE SET
                recipes=(excluded.recipes||h.recipes)[1:5]""",a,plan,state.days[slot.day].id,slot.position,recipe)
        }
        // A shared cook may affect days whose assignment itself did not move.
        val dates=(state.items+edit.after).filter { it.cook in edit.cooks }.map { it.day }
        val affected=dates.map { state.days[it].date }.toSet()
        // A shortfall must account for allocations and protected facts outside the affected days as well.
        val view=presentation.project(plans.days(a,plan).withEstimates(current.associateBy { it.id }),
            plans.cooks(a,plan),current,clock.instant())
        val days=view.days.filter { it.date in affected }
        val items=days.flatMap { it.items }
        val attached=items.mapTo(hashSetOf()) { it.plannedCookId }
        // Only a started batch can have released portions to display after its last item is removed.
        val cooks=view.cooks.filter {
            it.plannedCookId in attached ||
                (it.plannedCookId in edit.cooks && (it.status=="IN_PROGRESS" || it.status=="COMPLETED"))
        }
        val changed=items.filter { it.plannedCookId in edit.cooks }
        val details=edit.after.sortedWith(compareBy<Entry> { it.day }.thenBy { it.position }).map { row ->
            PlanAdjustmentDetail(date=state.days[row.day].date,mealType=row.meal.name,
                servingCount=row.halves.toBigDecimal().divide(java.math.BigDecimal.TWO).toPlainString(),
                selection=mapper.convertValue(row.raw.selection,RecipeSelection::class.java),
                requestedCookServings=row.ordered,itemId=row.id)
        }
        return ChangeResult(plan,next,ChangeResult.Status.APPLIED,changed.map { it.planItemId },
            cooks.map { it.plannedCookId }.filter { it in edit.cooks },details,warnings,
            changeId=change,affectedDays=days,cooks=cooks)
    }
}
