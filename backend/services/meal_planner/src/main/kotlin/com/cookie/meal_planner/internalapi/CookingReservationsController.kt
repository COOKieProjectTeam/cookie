package com.cookie.meal_planner.internalapi

import com.cookie.meal_planner.MealPlannerFailure
import com.cookie.meal_planner.generated.internalapi.api.CookingReservationsApi
import com.cookie.meal_planner.generated.internalapi.model.*
import com.cookie.meal_planner.persistence.*
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import tools.jackson.databind.ObjectMapper
import java.sql.Timestamp
import java.time.*
import java.util.UUID

@Controller
@ConditionalOnProperty(name=["cookie.meal-planner.mode"],havingValue="api",matchIfMissing=true)
class CookingReservationsController(
    private val access: ReservationAccess,private val db: MealPlannerDatabase,private val mapper: ObjectMapper,
    private val jobs: GenerationJobs,private val clock: Clock,
): CookingReservationsApi {
    private val sql get()=db.jdbc
    private fun <T:Any> ok(value:T)=ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value)
    private fun state(value:String)=ok(ReservationState(value))
    private fun decision(a:UUID,attempt:UUID)=sql.queryForList(
        "SELECT * FROM cook_start_reservations WHERE account_id=? AND attempt_id=?",a,attempt).singleOrNull()

    override fun reservePlannedCook(plannedCookId:UUID,xCookieUserToken:String,
        cookReservationInput: CookReservationInput, traceparent:String?) = with(cookReservationInput) {
        access.run(accountId) {
            val previous=decision(accountId,attemptId)
            if (previous!=null && (previous["planned_cook_id"]!=plannedCookId || previous["state"]!="RESERVED"))
                conflict("ATTEMPT_DECIDED")
            val row=sql.queryForList("""SELECT c.*,s.valid_until,s.period_id FROM planned_cooks c JOIN plans p USING(account_id,plan_id)
                JOIN planning_cycles y ON p.account_id=y.account_id AND p.cycle_id=y.cycle_id
                JOIN subscription_periods s ON y.account_id=s.account_id AND y.period_id=s.period_id
                WHERE c.account_id=? AND c.planned_cook_id=? AND p.status<>'ARCHIVED' AND y.status='ACTIVE'
                AND s.status='ACTIVE' AND EXISTS (SELECT FROM plan_items i WHERE i.account_id=c.account_id
                AND i.planned_cook_id=c.planned_cook_id AND i.active)""",accountId,plannedCookId).singleOrNull() ?: missing()
            val until=(row["valid_until"] as Timestamp).toInstant()
            if (clock.instant()>=until) throw MealPlannerFailure("PRO_REQUIRED",403)
            if (row["status"]!="PLANNED") conflict("COOK_UNAVAILABLE")
            val patch=sql.queryForList("SELECT settings::text FROM plan_week_settings WHERE account_id=? AND plan_id=?",
                String::class.java,accountId,row["plan_id"]).singleOrNull()
            if (patch!=null) {
                val settings=mapper.readValue(patch,com.cookie.meal_planner.generated.model.WeekSettingsPatch::class.java)
                val candidate=mapper.treeToValue(mapper.readTree(row["snapshot"].toString()).path("candidate"),
                    com.cookie.recipe.client.generated.model.RecipeCandidate::class.java)
                if (candidate.profile.confirmedAllergens.any(settings.additionalAllergies.orEmpty()::contains) ||
                    !candidate.profile.verifiedRestrictions.containsAll(settings.additionalRestrictions.orEmpty()) ||
                    candidate.ingredientIds.any(settings.excludedIngredientIds.orEmpty()::contains)) conflict("RESTRICTIONS_CHANGED")
            }
            if (previous==null && sql.update("""INSERT INTO cook_start_reservations
                (account_id,attempt_id,planned_cook_id,plan_id,state) VALUES(?,?,?,?,'RESERVED') ON CONFLICT DO NOTHING""",
                accountId,attemptId,plannedCookId,row["plan_id"])!=1) conflict("COOK_RESERVED")
            ok(CookReservation(accountId,attemptId,plannedCookId,mapper.readValue(row["selection"].toString(),RecipeSelection::class.java),
                row["selection_digest"] as String,row["review_digest"] as String,
                (row["requested_servings"] as java.math.BigDecimal).intValueExact(),until.atOffset(ZoneOffset.UTC),row["period_id"] as UUID))
        }
    }

    override fun settlePlannedCook(attemptId:UUID,cookDecision:CookDecision,traceparent:String?) = with(cookDecision) {
        access.run(accountId) {
            val commit=outcome.value=="COMMITTED"
            require(commit==(sessionId!=null))
            val old=decision(accountId,attemptId)
            if (old==null) {
                if(commit) conflict("MISSING_RESERVATION")
                sql.update("INSERT INTO planner_accounts(account_id) VALUES(?) ON CONFLICT DO NOTHING",accountId)
                sql.update("""INSERT INTO cook_start_reservations(account_id,attempt_id,planned_cook_id,state,decided_at)
                    VALUES(?,?,?,'ABORTED',clock_timestamp())""",accountId,attemptId,plannedCookId)
            } else {
                if (old["planned_cook_id"]!=plannedCookId) conflict("ATTEMPT_CONFLICT")
                if (old["state"]!="RESERVED") {
                    if (old["state"]!=outcome.value || old["session_id"]!=sessionId) conflict("ATTEMPT_CONFLICT")
                    return@run state(outcome.value)
                }
                sql.update("""UPDATE cook_start_reservations SET state=?,session_id=?,decided_at=clock_timestamp()
                    WHERE account_id=? AND attempt_id=?""",outcome.value,sessionId,accountId,attemptId)
                if (commit) {
                    val plan=old["plan_id"] as UUID
                    if (sql.update("""UPDATE planned_cooks SET status='IN_PROGRESS',version=version+1
                        WHERE account_id=? AND planned_cook_id=? AND status='PLANNED'""",accountId,plannedCookId)!=1)
                        conflict("COOK_CHANGED")
                    sql.update("INSERT INTO cook_session_facts VALUES(?,?,1,'IN_PROGRESS',NULL,NULL)",accountId,sessionId)
                    val status=sql.queryForObject("SELECT status FROM plans WHERE account_id=? AND plan_id=?",
                        String::class.java,accountId,plan)
                    if(status!="ARCHIVED") jobs.revise(accountId,plan,"APPROVED","COOK_STARTED")
                }
            }
            state(outcome.value)
        }
    }

    override fun updatePlannedCookSession(plannedCookId:UUID,sessionFact:SessionFact,traceparent:String?) = with(sessionFact) {
        access.run(accountId) {
            val row=sql.queryForList("""SELECT f.*,c.planned_unit,c.plan_id,p.status AS plan_status FROM cook_session_facts f
                JOIN cook_start_reservations r USING(account_id,session_id)
                JOIN planned_cooks c ON r.account_id=c.account_id AND r.planned_cook_id=c.planned_cook_id
                JOIN plans p ON c.account_id=p.account_id AND c.plan_id=p.plan_id
                WHERE f.account_id=? AND f.session_id=? AND r.planned_cook_id=?""",accountId,sessionId,plannedCookId)
                .singleOrNull() ?: missing()
            val current=row["version"] as Long
            val completed=status.value=="COMPLETED"
            val amount=actualYield?.toBigDecimal()
            val completion=completedAt?.toInstant()?.truncatedTo(java.time.temporal.ChronoUnit.MICROS)
            require(version>0 && completed==(completedAt!=null) && (amount==null || completed && amount.signum()>0 &&
                (row["planned_unit"]!="PIECE" || amount.stripTrailingZeros().scale()<=0)))
            if (current>=version) {
                if (current==version && (row["status"]!=status.value ||
                    (row["actual_yield"] as? java.math.BigDecimal)?.stripTrailingZeros()!=amount?.stripTrailingZeros() ||
                    (row["completed_at"] as? Timestamp)?.toInstant()!=completion)) conflict("FACT_CONFLICT")
                return@run state(row["status"] as String)
            }
            if(row["status"]!="IN_PROGRESS" && !(row["status"]=="COMPLETED" && completed)) conflict("FACT_CONFLICT")
            sql.update("""UPDATE cook_session_facts SET status=?,version=?,actual_yield=?,completed_at=?
                WHERE account_id=? AND session_id=?""",status.value,version,amount,completion?.let(Timestamp::from),accountId,sessionId)
            sql.update("UPDATE planned_cooks SET status=?,version=version+1 WHERE account_id=? AND planned_cook_id=?",
                status.value,accountId,plannedCookId)
            val plan=row["plan_id"] as UUID
            if (row["plan_status"]!="ARCHIVED") jobs.revise(accountId,plan,"APPROVED","COOK_FACT")
            state(status.value)
        }
    }
}
