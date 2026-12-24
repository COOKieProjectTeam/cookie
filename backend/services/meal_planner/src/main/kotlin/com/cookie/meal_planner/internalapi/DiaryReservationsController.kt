package com.cookie.meal_planner.internalapi

import com.cookie.meal_planner.generated.internalapi.api.DiaryReservationsApi
import com.cookie.meal_planner.generated.internalapi.model.*
import com.cookie.meal_planner.persistence.*
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import tools.jackson.databind.ObjectMapper
import java.time.LocalDate
import java.util.UUID

@Controller
@ConditionalOnProperty(name=["cookie.meal-planner.mode"],havingValue="api",matchIfMissing=true)
class DiaryReservationsController(
    private val access:ReservationAccess,private val db:MealPlannerDatabase,private val jobs:GenerationJobs,
    private val mapper:ObjectMapper,
): DiaryReservationsApi {
    private val sql get()=db.jdbc
    private fun <T:Any> ok(value:T)=ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value)
    private fun state(value:String)=ok(ReservationState(value))
    private fun pending(a:UUID,id:UUID)=sql.queryForList("""SELECT * FROM diary_reservations
        WHERE account_id=? AND attempt_id=?""",a,id).singleOrNull()

    override fun reserveDiaryAssignment(planItemId: UUID,xCookieUserToken: String,diaryAttempt: DiaryAttempt,
                                        traceparent:String?)=with(diaryAttempt) {
        access.run(accountId) {
            val existing=pending(accountId,attemptId)
            if (existing!=null && (existing["state"]!="RESERVED" || existing["plan_item_id"]!=planItemId))
                conflict("ATTEMPT_DECIDED")
            val row=sql.queryForList("""SELECT i.*,c.selection,c.requested_servings,r.session_id FROM plan_items i
                JOIN plans p USING(account_id,plan_id) JOIN planned_cooks c USING(account_id,plan_id,planned_cook_id)
                JOIN planning_cycles y ON p.account_id=y.account_id AND p.cycle_id=y.cycle_id
                JOIN subscription_periods s ON y.account_id=s.account_id AND y.period_id=s.period_id
                LEFT JOIN cook_start_reservations r ON r.account_id=i.account_id AND r.planned_cook_id=i.planned_cook_id
                    AND r.state='COMMITTED'
                WHERE i.account_id=? AND i.plan_item_id=? AND i.active AND p.status<>'ARCHIVED'
                AND s.status='ACTIVE' AND (s.valid_from,s.valid_from_submicro_ns)<=(statement_timestamp(),0)
                AND (s.valid_until,s.valid_until_submicro_ns)>(clock_timestamp(),0)
                AND y.status='ACTIVE'""",accountId,planItemId)
                .singleOrNull() ?: missing()
            if(existing==null) sql.update("""INSERT INTO diary_reservations(account_id,attempt_id,plan_id,plan_item_id,state,reserved_session_id)
                VALUES(?,?,?,?,'RESERVED',?)""",accountId,attemptId,row["plan_id"],planItemId,row["session_id"])
            val session=if (existing==null) row["session_id"] else existing["reserved_session_id"]
            ok(DiaryAssignment(accountId,attemptId,planItemId,row["planned_cook_id"] as UUID,
                mapper.readValue(row["selection"].toString(),RecipeSelection::class.java),
                row["serving_count"].toString(),row["planned_amount"].toString(),row["planned_unit"] as String,
                (row["requested_servings"] as java.math.BigDecimal).intValueExact(),session as UUID?))
        }
    }

    private fun day(account: UUID,date: LocalDate,version: Long) {
        require(version>0)
        sql.update("""INSERT INTO diary_day_versions AS d VALUES(?,?,?) ON CONFLICT(account_id,local_date)
            DO UPDATE SET version=greatest(d.version,excluded.version)""",account,date,version)
    }

    private fun revise(account: UUID,plan: UUID,reason: String) {
        val status=sql.queryForObject("SELECT status FROM plans WHERE account_id=? AND plan_id=?",String::class.java,account,plan)
        if(status!="ARCHIVED") jobs.revise(account,plan,"PUBLISHED",reason)
    }

    override fun settleDiaryAssignment(attemptId:UUID,diaryDecision: DiaryDecision,traceparent:String?)=with(diaryDecision) {
        access.run(accountId) {
            val commit=outcome.value=="COMMITTED"
            val fields=listOf(mealId,dishId,factVersion,eatenDate,dayVersion)
            require(if(commit) fields.none { it==null } else fields.all { it==null })
            val decision=mapper.writeValueAsString(diaryDecision)
            val row=pending(accountId,attemptId)
            if (row==null) {
                if(commit) conflict("MISSING_RESERVATION")
                sql.update("INSERT INTO planner_accounts(account_id) VALUES(?) ON CONFLICT DO NOTHING",accountId)
                sql.update("""INSERT INTO diary_reservations(account_id,attempt_id,plan_item_id,state,decision)
                    VALUES(?,?,?,'ABORTED',?::jsonb)""",accountId,attemptId,planItemId,decision)
                return@run state("ABORTED")
            }
            if (row["plan_item_id"]!=planItemId) conflict("ATTEMPT_CONFLICT")
            if(row["state"]!="RESERVED") {
                if(mapper.readValue(row["decision"].toString(),DiaryDecision::class.java)!=diaryDecision)
                    conflict("ATTEMPT_CONFLICT")
                return@run state(outcome.value)
            }
            sql.update("""UPDATE diary_reservations SET state=?,decision=?::jsonb WHERE account_id=? AND attempt_id=?""",
                outcome.value,decision,accountId,attemptId)
            if(commit) {
                val plan=row["plan_id"] as UUID
                val initial=DiaryLinkChange(accountId,planItemId,requireNotNull(mealId),requireNotNull(factVersion),
                    requireNotNull(eatenDate),requireNotNull(dayVersion),true)
                require(initial.factVersion>0)
                if (sql.update("""INSERT INTO diary_fact_links VALUES(?,?,?,?,?,?,?,true,?::jsonb)
                    ON CONFLICT DO NOTHING""",accountId,plan,planItemId,dishId,mealId,factVersion,eatenDate,
                    mapper.writeValueAsString(initial))!=1) conflict("DISH_ALREADY_LINKED")
                day(accountId,initial.eatenDate,initial.dayVersion)
                revise(accountId,plan,"DIARY_ADDED")
            }
            state(outcome.value)
        }
    }

    override fun updateDiaryFactLink(dishId:UUID,diaryLinkChange:DiaryLinkChange,traceparent:String?)=with(diaryLinkChange) {
        access.run(accountId) {
            require(factVersion>0 && dayVersion>0 && (previousDate==null)==(previousDayVersion==null))
            val old=sql.queryForList("SELECT * FROM diary_fact_links WHERE account_id=? AND dish_id=?",accountId,dishId)
                .singleOrNull() ?: missing()
            if (old["plan_item_id"]!=planItemId) conflict("DISH_ALREADY_LINKED")
            val prior=mapper.readValue(old["snapshot"].toString(),DiaryLinkChange::class.java)
            if (factVersion<=prior.factVersion) {
                if(factVersion==prior.factVersion && prior!=diaryLinkChange) conflict("FACT_CONFLICT")
                return@run state(if(prior.active) "ACTIVE" else "REMOVED")
            }
            if(!prior.active && active) conflict("LINK_REMOVED")
            if (prior.eatenDate!=eatenDate) {
                if(previousDate!=prior.eatenDate) conflict("MISSING_FACT_VERSION")
                day(accountId,requireNotNull(previousDate),requireNotNull(previousDayVersion))
            } else require(previousDate==null)
            day(accountId,eatenDate,dayVersion)
            sql.update("""UPDATE diary_fact_links SET meal_id=?,fact_version=?,eaten_date=?,active=?,snapshot=?::jsonb
                WHERE account_id=? AND dish_id=?""",mealId,factVersion,eatenDate,active,
                mapper.writeValueAsString(diaryLinkChange),accountId,dishId)
            revise(accountId,old["plan_id"] as UUID,"DIARY_UPDATED")
            state(if(active) "ACTIVE" else "REMOVED")
        }
    }
}
