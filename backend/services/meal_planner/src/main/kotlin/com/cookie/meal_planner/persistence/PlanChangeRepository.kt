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
    val cook: UUID, val family: UUID, val status: String, val ordered: Int, val raw: RecipeCandidate,
    val actual: java.math.BigDecimal?=null, val completed: java.time.Instant?=null, val total: RecipeNutrition?=null,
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

internal data class DayRow(val id: UUID,val date: LocalDate,val kind: String)
internal data class UndoRows(val before: List<Entry>, val after: Set<UUID>, val days: Map<Int,String>)
internal data class CurrentPlan(
    val plan: UUID,val revision: Long,val status: String,val job: Job,val days: List<DayRow>,val items: List<Entry>,
    val settings: WeekSettingsPatch?, val recent: Map<Pair<UUID,Int>,Set<UUID>>, val undo: UndoRows?,
) {
    fun find(id: UUID?)=items.singleOrNull { it.id==id } ?: missing()
    fun options(row: Entry)=recent[days[row.day].id to row.position].orEmpty()
}

internal data class Edit(
    val before: List<Entry>,val after: List<Entry>,val days: Map<Int,String> = emptyMap(),
    val predecessors: Map<UUID,UUID> = emptyMap(), val shuffle: Pair<Entry,UUID>? = null, val targets: Map<Int,String?> = emptyMap(),
) {
    val cooks=(before+after).map { it.cook }.distinct()
}

@Repository
internal class PlanChangeRepository(
    private val db: MealPlannerDatabase,private val jobs: GenerationJobs,private val mapper: ObjectMapper,
) {
    private val sql get()=db.jdbc
    private fun json(value: Any) = mapper.writeValueAsString(value)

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
            LEFT JOIN cook_start_reservations r ON r.account_id=c.account_id AND r.planned_cook_id=c.planned_cook_id
                AND r.state='COMMITTED'
            LEFT JOIN cook_session_facts f ON r.account_id=f.account_id AND r.session_id=f.session_id
            WHERE i.account_id=? AND i.plan_id=? AND ((?::uuid IS NULL AND i.active) OR
                i.plan_item_id IN (SELECT h.before_id FROM plan_item_history h WHERE h.account_id=i.account_id
                AND h.plan_id=i.plan_id AND h.change_id=?)) ORDER BY d.day_index,i.position""", { rs,_ ->
            Entry(rs.getObject("plan_item_id",UUID::class.java),rs.getInt("day_index"),rs.getInt("position"),
                Meal.valueOf(rs.getString("meal_type")),PlanChanges.halves(rs.getBigDecimal("serving_count").toPlainString()),
                rs.getObject("planned_cook_id",UUID::class.java),rs.getObject("purchase_family_id",UUID::class.java),
                rs.getString("status"),rs.getBigDecimal("requested_servings").intValueExact(),
                mapper.readValue(rs.getString("card"),RecipeCandidate::class.java),
                rs.getBigDecimal("actual_yield"),rs.getTimestamp("completed_at")?.toInstant(),
                rs.getString("batch_total")?.let { mapper.readValue(it,RecipeNutrition::class.java) })
        },a,plan,prior,prior)

    fun load(caller: Access,plan: UUID,expected: Long,undoId: UUID?=null): CurrentPlan {
        val a=caller.account
        val status=version(a,plan,expected)
        val days=sql.query("SELECT * FROM plan_days WHERE account_id=? AND plan_id=? ORDER BY day_index",
            { rs,_ -> DayRow(rs.getObject("day_id",UUID::class.java),rs.getObject("local_date",LocalDate::class.java),
                rs.getString("kind")) },a,plan)
        val job=jobs.job(a,sql.queryForObject("SELECT job_id FROM generation_jobs WHERE account_id=? AND result_plan_id=?",
            UUID::class.java,a,plan)!!)
        val prefs=sql.queryForList("SELECT settings::text FROM plan_week_settings WHERE account_id=? AND plan_id=?",
            String::class.java,a,plan).singleOrNull()?.let { mapper.readValue(it,WeekSettingsPatch::class.java) }
        val recent=sql.query("SELECT * FROM alternative_history WHERE account_id=? AND plan_id=?", { rs,_ ->
            (rs.getObject("day_id",UUID::class.java) to rs.getInt("position")) to
                (rs.getArray("recipes").array as Array<*>).filterIsInstance<UUID>().toSet()
        },a,plan).toMap()
        val undo=undoId?.let { id ->
            val old=sql.queryForList("""SELECT before_days::text FROM plan_changes WHERE account_id=? AND plan_id=?
                AND change_id=? AND revision=? AND operation<>'UNDO'""",String::class.java,a,plan,id,expected)
                .singleOrNull() ?: conflict("UNDO_UNAVAILABLE")
            val after=sql.queryForList("""SELECT after_id FROM plan_item_history WHERE account_id=? AND plan_id=?
                AND change_id=? AND after_id IS NOT NULL""",UUID::class.java,a,plan,id).filterNotNull().toSet()
            UndoRows(entries(a,plan,id),after,mapper.readTree(old).properties().associate { it.key.toInt() to it.value.asString() })
        }
        return CurrentPlan(plan,expected,status,job,days,entries(a,plan),prefs,recent,undo)
    }

    fun settings(a: UUID,plan: UUID,patch: WeekSettingsPatch): MealPlanMutationResult {
        val status=version(a,plan,patch.expectedRevision)
        if (sql.queryForObject("""SELECT EXISTS(SELECT FROM cook_start_reservations
            WHERE account_id=? AND plan_id=? AND state='RESERVED')""",Boolean::class.java,a,plan)==true) conflict("COOK_RESERVED")
        val revision=jobs.revise(a,plan,status,"SETTINGS")
        sql.update("""INSERT INTO plan_week_settings AS w VALUES(?,?,?,jsonb_strip_nulls(?::jsonb)) ON CONFLICT(account_id,plan_id)
            DO UPDATE SET version=excluded.version,settings=w.settings || jsonb_strip_nulls(excluded.settings)""",a,plan,revision,json(patch))
        return MealPlanMutationResult(plan,revision,status)
    }

    fun checkProtection(a: UUID,plan: UUID,edit: Edit) {
        val busy=sql.queryForList("""SELECT planned_cook_id FROM cook_start_reservations WHERE account_id=?
            AND plan_id=? AND state='RESERVED'""",UUID::class.java,a,plan)
        if (edit.cooks.any(busy::contains)) conflict("COOK_RESERVED")
        val protected=sql.queryForList("""SELECT plan_item_id FROM diary_reservations WHERE account_id=?
            AND plan_id=? AND state='RESERVED' UNION SELECT plan_item_id FROM diary_fact_links
            WHERE account_id=? AND plan_id=? AND active""",UUID::class.java,a,plan,a,plan)
        if (edit.before.any { it.id in protected }) conflict("DIARY_PROTECTED")
    }

    fun save(a: UUID,state: CurrentPlan,edit: Edit,kind: String,exact: Map<UUID,Composition>,change: UUID): Long {
        val plan=state.plan
        val status=version(a,plan,state.revision)
        checkProtection(a,plan,edit)
        val next=jobs.revise(a,plan,status,kind)
        sql.update("""INSERT INTO plan_changes(account_id,plan_id,change_id,revision,operation,before_days)
            VALUES(?,?,?,?,?,?::jsonb)""",a,plan,change,next,kind,json(edit.days.mapValues { state.days[it.key].kind }))
        edit.days.forEach { (index,dayType) ->
            sql.update("UPDATE plan_days SET kind=?,targets=?::jsonb WHERE account_id=? AND plan_id=? AND day_id=?",
                dayType,edit.targets[index],a,plan,state.days[index].id)
        }
        edit.before.forEach { old ->
            if (sql.update("""UPDATE plan_items SET active=false,version=version+1
                WHERE account_id=? AND plan_id=? AND plan_item_id=? AND active""",a,plan,old.id)!=1) conflict("PLAN_CHANGED")
        }
        val kept=(state.items-edit.before.toSet()+edit.after).mapTo(hashSetOf()) { it.cook }
        edit.before.filter { it.status=="PLANNED" && it.cook !in kept }.distinctBy { it.cook }.forEach { old ->
            val end=if (old.cook in edit.predecessors.values) "SUPERSEDED" else "REMOVED"
            if(sql.update("""UPDATE planned_cooks SET status=?,version=version+1 WHERE account_id=? AND plan_id=?
                AND planned_cook_id=? AND status='PLANNED'""",end,a,plan,old.cook)!=1) conflict("COOK_CHANGED")
        }
        for ((cook,details) in exact) {
            val row=edit.after.first { it.cook==cook }
            val raw=row.raw
            val card=row.card
            val snapshot=mapOf("title" to raw.title,"candidate" to raw,"composition" to details)
            sql.update("""INSERT INTO planned_cooks(account_id,plan_id,planned_cook_id,purchase_family_id,
                recipe_id,recipe_version,selection,selection_digest,review_digest,snapshot,base_servings,
                requested_servings,serving_size,planned_unit,expected_yield,status)
                VALUES(?,?,?,?,?,?,?::jsonb,?,?,?::jsonb,?,?,?,?,?,'PLANNED')""",a,plan,cook,row.family,card.recipeId,
                card.version,json(raw.selection),card.digest,card.review,json(snapshot),card.baseServings.toBigDecimal(),
                row.ordered.toBigDecimal(),card.servingSize.toBigDecimal(),card.unit.name,details.basisYield.value.toBigDecimal())
            edit.predecessors[cook]?.let { previous ->
                sql.update("INSERT INTO planned_cook_lineage VALUES(?,?,?,?,?)",a,plan,previous,cook,kind)
            }
        }
        edit.after.forEach { row ->
            val card=row.card
            val count=row.halves.toBigDecimal().divide(java.math.BigDecimal.TWO)
            sql.update("""INSERT INTO plan_items(account_id,plan_id,plan_item_id,day_id,planned_cook_id,
                meal_type,position,serving_size,planned_unit,serving_count,planned_amount,nutrition)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?::jsonb)""",a,plan,row.id,state.days[row.day].id,row.cook,
                row.meal.name,row.position,card.servingSize.toBigDecimal(),card.unit.name,count,card.amount(row.halves),
                json(row.raw.allocations.getValue(row.halves.toString())))
        }
        val after=edit.after.associateBy { it.id }
        var index=0
        fun history(before: UUID?,successor: UUID?) {
            sql.update("INSERT INTO plan_item_history VALUES(?,?,?,?,?,?)",a,plan,change,index++,before,successor)
        }
        edit.before.forEach { old -> history(old.id,edit.after.singleOrNull { it.position==old.position && it.day==old.day }?.id) }
        after.values.filter { row -> edit.before.none { it.day==row.day && it.position==row.position } }
            .forEach { history(null,it.id) }
        edit.shuffle?.let { (slot,recipe) ->
            sql.update("""INSERT INTO alternative_history AS h VALUES(?,?,?,?,ARRAY[?::uuid])
                ON CONFLICT(account_id,plan_id,day_id,position) DO UPDATE SET
                recipes=(excluded.recipes||h.recipes)[1:5]""",a,plan,state.days[slot.day].id,slot.position,recipe)
        }
        return next
    }
}
