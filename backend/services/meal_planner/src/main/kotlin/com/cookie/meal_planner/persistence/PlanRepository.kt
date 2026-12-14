package com.cookie.meal_planner.persistence

import com.cookie.meal_planner.application.PlanningPeriod
import com.cookie.meal_planner.generated.model.*
import org.springframework.stereotype.Repository
import java.time.*

@Repository
class PlanRepository(private val db: MealPlannerDatabase, private val clock: Clock, private val mapper: tools.jackson.databind.ObjectMapper) {
    fun calendar(period: PlanningPeriod, date: LocalDate): MealPlanCalendarResult {
        val account = period.accountId
        val now = clock.instant()
        val weeks = db.jdbc.query("""SELECT p.*,c.zone_id FROM plans p
            JOIN planning_cycles c USING(account_id,cycle_id)
            WHERE p.account_id=? AND p.status<>'ARCHIVED' AND
              (? BETWEEN p.start_date AND p.end_date OR
                (timezone(c.zone_id,?::timestamptz)::date BETWEEN p.start_date-7 AND p.end_date))
            ORDER BY p.start_date""", { row, _ ->
            val start = row.getObject("start_date",LocalDate::class.java)
            val end = row.getObject("end_date",LocalDate::class.java)
            val zone = row.getString("zone_id")
            val covered = period.validUntil >= end.plusDays(1).atStartOfDay(ZoneId.of(zone)).toInstant()
            PlannerWeek(planId=row.getObject("plan_id",java.util.UUID::class.java),revision=row.getLong("revision"),
                startDate=start,endDate=end,status=row.getString("status"),zoneId=zone,
                renewalConfirmed=covered,coverageWarning=!covered)
        },account,date,java.sql.Timestamp.from(now))
        val found = weeks.singleOrNull { !date.isBefore(it.startDate) && !date.isAfter(it.endDate) }
        val job = db.jdbc.queryForList("""SELECT j.job_id,j.error_code FROM generation_jobs j
            JOIN planning_cycles c USING(account_id,cycle_id)
            WHERE j.account_id=? AND ? BETWEEN j.week_start AND j.week_start+6
            AND c.status='ACTIVE' AND j.state<>'COMPLETED'
            ORDER BY j.created_at DESC LIMIT 1""",account,date).firstOrNull()
        return MealPlanCalendarResult(date=date, weeks=weeks, planId=found?.planId,
            jobId=job?.get("job_id") as? java.util.UUID, accessUntil=period.validUntil.atOffset(ZoneOffset.UTC),
            reason=if (found!=null) null else if (job==null) "NO_PLAN" else job["error_code"] as? String)
    }

    fun week(period: PlanningPeriod,id: java.util.UUID): PlannerWeek {
        val account=period.accountId
        val date=db.jdbc.queryForList("""SELECT start_date FROM plans
            WHERE account_id=? AND plan_id=? AND status<>'ARCHIVED'""",LocalDate::class.java,account,id)
            .singleOrNull() ?: missing()
        return calendar(period,date).weeks.single { it.planId==id }
    }

    fun plan(period: PlanningPeriod,id: java.util.UUID): MealPlan {
        val account=period.accountId
        val week=week(period,id)
        val cooks=db.jdbc.query("""SELECT c.*,snapshot->>'title' AS title,r.session_id,r.state AS reservation,
            f.version AS session_version,f.actual_yield,f.completed_at,
            (SELECT coalesce(sum(i.planned_amount),0) FROM plan_items i
                WHERE i.account_id=c.account_id AND i.planned_cook_id=c.planned_cook_id AND i.active) AS allocated
            FROM planned_cooks c LEFT JOIN cook_start_reservations r
              ON c.account_id=r.account_id AND c.planned_cook_id=r.planned_cook_id AND r.state<>'ABORTED'
            LEFT JOIN cook_session_facts f ON r.account_id=f.account_id AND r.session_id=f.session_id
            WHERE c.account_id=? AND c.plan_id=? AND c.status NOT IN ('SUPERSEDED','REMOVED') ORDER BY c.planned_cook_id""",
            { row,_ -> PlannedCook(row.getObject("planned_cook_id",java.util.UUID::class.java),
                mapper.readValue(row.getString("selection"),RecipeSelection::class.java),
                row.getBigDecimal("base_servings").intValueExact(),row.getBigDecimal("requested_servings").intValueExact(),
                row.getBigDecimal("expected_yield").toPlainString(),row.getString("planned_unit"),
                if(row.getString("reservation")=="RESERVED") "RESERVED" else row.getString("status"),
                row.getLong("version"),row.getString("title") ?: "",
                sessionId=row.getObject("session_id",java.util.UUID::class.java),
                sessionVersion=row.getObject("session_version") as? Long,
                completedAt=row.getTimestamp("completed_at")?.toInstant()?.atOffset(ZoneOffset.UTC),
                actualYield=row.getBigDecimal("actual_yield")?.toPlainString(),
                shortfall=row.getBigDecimal("actual_yield")?.let {
                    (row.getBigDecimal("allocated")-it).max(java.math.BigDecimal.ZERO).toPlainString()
                },
                releasedAmount=(row.getBigDecimal("expected_yield")-row.getBigDecimal("allocated")).toPlainString()) },account,id)
        val items=db.jdbc.query("""SELECT i.*,EXISTS(SELECT FROM diary_reservations d WHERE d.account_id=i.account_id
                AND d.plan_item_id=i.plan_item_id AND d.state='RESERVED') AS pending,
                (SELECT count(*) FROM diary_fact_links f WHERE f.account_id=i.account_id AND f.plan_item_id=i.plan_item_id
                    AND f.active) AS links FROM plan_items i WHERE i.account_id=? AND i.plan_id=? AND i.active
            ORDER BY day_id,position""", { row,_ ->
            row.getObject("day_id") to MealPlanItem(row.getObject("plan_item_id",java.util.UUID::class.java),
                row.getObject("planned_cook_id",java.util.UUID::class.java),row.getString("meal_type"),row.getInt("position"),
                row.getBigDecimal("serving_count").toPlainString(),row.getBigDecimal("planned_amount").toPlainString(),
                row.getString("planned_unit"),mapper.readValue(row.getString("nutrition"),RecipeNutrition::class.java),
                if(row.getBoolean("pending")) "PENDING" else "UNKNOWN","UNKNOWN",row.getInt("links"))
        },account,id).groupBy({it.first},{it.second})
        val days=db.jdbc.query("SELECT * FROM plan_days WHERE account_id=? AND plan_id=? ORDER BY local_date",
            { row,_ -> MealPlanDay(row.getObject("local_date",LocalDate::class.java),row.getString("kind"),
                items[row.getObject("day_id")].orEmpty()) },account,id)
        return MealPlan(week,days,cooks,"REQUIRES_REVIEW",period.validUntil.atOffset(ZoneOffset.UTC))
    }
}
