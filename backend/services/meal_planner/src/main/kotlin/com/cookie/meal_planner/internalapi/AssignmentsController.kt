package com.cookie.meal_planner.internalapi

import com.cookie.meal_planner.generated.internalapi.api.PlanAssignmentsApi
import com.cookie.meal_planner.generated.internalapi.model.*
import com.cookie.meal_planner.persistence.*
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import tools.jackson.databind.ObjectMapper
import java.time.Clock
import java.time.ZoneOffset
import java.util.UUID

@Controller
@ConditionalOnProperty(name=["cookie.meal-planner.mode"],havingValue="api",matchIfMissing=true)
class AssignmentsController(
    private val access:AssignmentAccess,private val db:MealPlannerDatabase,private val mapper:ObjectMapper,
    private val clock: Clock,
): PlanAssignmentsApi {
    private fun <T:Any> ok(value:T)=ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value)

    private fun assignment(account:UUID,id:UUID,forDiary:Boolean):Map<String,Any?> {
        val target=if(forDiary) "i.plan_item_id" else "c.planned_cook_id"
        val row=db.jdbc.queryForList("""SELECT c.*,i.plan_item_id,i.active,i.serving_count,i.planned_amount,i.nutrition,
            f.session_id,p.revision,p.status AS plan_status,y.status AS cycle_status,s.status AS period_status,
            s.valid_from,s.valid_from_submicro_ns,s.valid_until,s.valid_until_submicro_ns,s.period_id,
            c.snapshot->>'title' AS title,c.snapshot#>>'{composition,serving}' AS serving,
            c.snapshot#>>'{composition,basisYield}' AS basis_yield,c.snapshot#>>'{composition,nutritionTotal}' AS total,
            c.snapshot#>>'{candidate,portionPolicy}' AS portion_policy
            FROM planned_cooks c JOIN plan_items i USING(account_id,plan_id,planned_cook_id)
            JOIN plans p USING(account_id,plan_id) JOIN planning_cycles y USING(account_id,cycle_id)
            JOIN subscription_periods s USING(account_id,period_id)
            LEFT JOIN cook_session_facts f USING(account_id,plan_id,planned_cook_id)
            WHERE c.account_id=? AND $target=? ORDER BY i.active DESC LIMIT 1""",account,id).singleOrNull() ?: missing()
        if (row["period_status"]!="ACTIVE" || row["cycle_status"]!="ACTIVE" || clock.instant()>=row.periodEnd() ||
            clock.instant()<(row["valid_from"] as java.sql.Timestamp).toInstant().plusNanos(
                (row["valid_from_submicro_ns"] as Number).toLong())) throw com.cookie.meal_planner.MealPlannerFailure("PRO_REQUIRED",403)
        if (row["plan_status"]=="ARCHIVED" || row["active"]!=true) conflict("ASSIGNMENT_CHANGED")
        return row
    }

    override fun getPlannedCookAssignment(plannedCookId:UUID,accountId:UUID,xCookieUserToken:String,traceparent:String?) =
        access.run(accountId) {
            val row=assignment(accountId,plannedCookId,false)
            if (row["status"]!="PLANNED") conflict("COOK_UNAVAILABLE")
            ok(PlannedCookAssignment(accountId,row["plan_id"] as UUID,row["revision"] as Long,plannedCookId,
                mapper.readValue(row["selection"].toString(),RecipeSelection::class.java),
                row["selection_digest"] as String,row["review_digest"] as String,
                (row["requested_servings"] as java.math.BigDecimal).intValueExact(),row.periodEnd().atOffset(ZoneOffset.UTC),
                row["period_id"] as UUID))
        }

    override fun getDiaryAssignment(planItemId:UUID,accountId:UUID,xCookieUserToken:String,traceparent:String?) =
        access.run(accountId) {
            val row=assignment(accountId,planItemId,true)
            ok(DiaryAssignment(accountId,row["plan_id"] as UUID,row["revision"] as Long,planItemId,row["planned_cook_id"] as UUID,
                mapper.readValue(row["selection"].toString(),RecipeSelection::class.java),
                row["serving_count"].toString(),row["planned_amount"].toString(),row["planned_unit"] as String,
                (row["requested_servings"] as java.math.BigDecimal).intValueExact(),row["session_id"] as UUID?,
                selectionDigest=row["selection_digest"] as String,reviewDigest=row["review_digest"] as String,
                title=row["title"] as String?,
                serving=mapper.readValue(row["serving"] as String,RecipeOutputAmount::class.java),
                basisYield=mapper.readValue(row["basis_yield"] as String,RecipeOutputAmount::class.java),
                nutrition=mapper.readValue(row["nutrition"].toString(),RecipeNutrition::class.java),
                nutritionTotal=mapper.readValue(row["total"] as String,RecipeNutrition::class.java),
                portionPolicy=(row["portion_policy"] as String?)?.let { mapper.readValue(it,PlannerPortionPolicy::class.java) }))
        }
}
