package com.cookie.meal_planner.persistence

import com.cookie.meal_planner.application.PlanningPeriod
import com.cookie.meal_planner.generated.model.*
import org.springframework.stereotype.Repository
import java.time.*
import java.util.UUID

data class WaitingWeek(val anchor: LocalDate?)

data class CalendarIndex(val weeks: List<PlannerWeek>, val jobs: List<MealPlanJob>, val waiting: WaitingWeek?)

@Repository
class PlanRepository(private val db: MealPlannerDatabase, private val mapper: tools.jackson.databind.ObjectMapper) {
    fun calendar(period: PlanningPeriod, from: LocalDate, to: LocalDate): CalendarIndex {
        val account=period.accountId
        val weeks=weeks(period,"p.start_date<=? AND p.end_date>=?",to,from)
        // Keep the latest attempt first. Filtering before DISTINCT ON would resurrect an older failure.
        val jobs=db.jdbc.query("""SELECT * FROM (
            SELECT DISTINCT ON (j.week_start) j.* FROM generation_jobs j
            JOIN planning_cycles c USING(account_id,cycle_id)
            WHERE j.account_id=? AND j.week_start<=? AND j.week_start+6>=? AND c.status='ACTIVE'
            ORDER BY j.week_start,j.created_at DESC,j.job_id DESC
            ) latest WHERE state<>'COMPLETED' ORDER BY week_start""",
            { rs,_ -> readJob(rs).dto() },account,to,from)
        val waiting=db.jdbc.query("""SELECT anchor_date FROM planning_cycles
            WHERE account_id=? AND status='WAITING_FOR_INPUT'""",
            { rs,_ -> WaitingWeek(rs.getObject("anchor_date",LocalDate::class.java)) },account).singleOrNull()
        return CalendarIndex(weeks,jobs,waiting)
    }

    private fun weeks(period: PlanningPeriod, filter: String, vararg args: Any) =
        db.jdbc.query("""SELECT p.*,c.zone_id,notice.job_id AS notice_job,notice.notify_ready
            FROM plans p JOIN planning_cycles c USING(account_id,cycle_id)
            LEFT JOIN LATERAL (
                SELECT job_id,notify_ready FROM generation_jobs j
                WHERE j.account_id=p.account_id AND j.result_plan_id=p.plan_id AND j.week_index=0
                ORDER BY j.created_at DESC,j.job_id DESC LIMIT 1
            ) notice ON p.week_index=0
            WHERE p.account_id=? AND p.status<>'ARCHIVED' AND $filter ORDER BY p.start_date""", { row, _ ->
            val start = row.getObject("start_date",LocalDate::class.java)
            val end = row.getObject("end_date",LocalDate::class.java)
            val zone = row.getString("zone_id")
            val covered = period.validUntil >= end.plusDays(1).atStartOfDay(ZoneId.of(zone)).toInstant()
            PlannerWeek(planId=row.getObject("plan_id",UUID::class.java),revision=row.getLong("revision"),
                startDate=start,endDate=end,status=row.getString("status"),zoneId=zone,
                renewalConfirmed=covered,coverageWarning=!covered,
                firstWeekNotification=row.getObject("notice_job",UUID::class.java)?.let {
                    PlannerNotificationPreference(it,row.getBoolean("notify_ready"))
                })
        },period.accountId,*args)

    fun week(period: PlanningPeriod,id: UUID): PlannerWeek =
        weeks(period,"p.plan_id=?",id).singleOrNull() ?: missing()

    fun plan(period: PlanningPeriod,id: UUID) = MealPlan(week(period,id),days(period.accountId,id),
        cooks(period.accountId,id),"REQUIRES_REVIEW",period.validUntil.atOffset(ZoneOffset.UTC))

    fun cooks(account: UUID,id: UUID): List<PlannedCook> {
        return db.jdbc.query("""SELECT c.*,snapshot->>'title' AS title,f.session_id,
            snapshot#>>'{candidate,photoUrl}' AS photo_url,
            (snapshot#>>'{candidate,profile,activeSeconds}')::integer AS active_seconds,
            (snapshot#>>'{candidate,profile,totalSeconds}')::integer AS total_seconds,
            f.version AS session_version,f.actual_yield,f.completed_at,
            (SELECT coalesce(sum(i.planned_amount),0) FROM plan_items i
                WHERE i.account_id=c.account_id AND i.planned_cook_id=c.planned_cook_id AND i.active) AS allocated
            FROM planned_cooks c LEFT JOIN cook_session_facts f USING(account_id,plan_id,planned_cook_id)
            WHERE c.account_id=? AND c.plan_id=? AND c.status NOT IN ('SUPERSEDED','REMOVED') ORDER BY c.planned_cook_id""",
            { row,_ -> PlannedCook(row.getObject("planned_cook_id",java.util.UUID::class.java),
                mapper.readValue(row.getString("selection"),RecipeSelection::class.java),
                row.getBigDecimal("base_servings").intValueExact(),row.getBigDecimal("requested_servings").intValueExact(),
                row.getBigDecimal("expected_yield").toPlainString(),row.getString("planned_unit"),
                row.getString("status"),
                row.getLong("version"),row.getString("title") ?: "",
                photoUrl=row.getString("photo_url"),activeSeconds=row.getObject("active_seconds") as Int?,
                totalSeconds=row.getObject("total_seconds") as Int?,
                sessionId=row.getObject("session_id",java.util.UUID::class.java),
                sessionVersion=row.getObject("session_version") as? Long,
                completedAt=row.getTimestamp("completed_at")?.toInstant()?.atOffset(ZoneOffset.UTC),
                actualYield=row.getBigDecimal("actual_yield")?.toPlainString(),
                shortfall=row.getBigDecimal("actual_yield")?.let {
                    (row.getBigDecimal("allocated")-it).max(java.math.BigDecimal.ZERO).toPlainString()
                },
                releasedAmount=(row.getBigDecimal("expected_yield")-row.getBigDecimal("allocated")).toPlainString()) },account,id)
    }

    fun days(account: UUID,id: UUID): List<MealPlanDay> {
        val items=db.jdbc.query("""SELECT i.*,c.snapshot#>>'{candidate,portionPolicy}' AS portion_policy,
                (SELECT count(*) FROM diary_fact_links f WHERE f.account_id=i.account_id AND f.plan_item_id=i.plan_item_id
                    AND f.active) AS links FROM plan_items i
                JOIN planned_cooks c USING(account_id,plan_id,planned_cook_id) WHERE i.account_id=? AND i.plan_id=? AND i.active
            ORDER BY day_id,position""", { row,_ ->
            val links=row.getInt("links")
            val completion=when {
                links>0 -> "EATEN"
                row.getTimestamp("skipped_at")!=null -> "SKIPPED"
                else -> "PLANNED"
            }
            row.getObject("day_id") to MealPlanItem(row.getObject("plan_item_id",java.util.UUID::class.java),
                row.getObject("planned_cook_id",java.util.UUID::class.java),row.getString("meal_type"),row.getInt("position"),
                row.getBigDecimal("serving_count").toPlainString(),row.getBigDecimal("planned_amount").toPlainString(),
                row.getString("planned_unit"),mapper.readValue(row.getString("nutrition"),RecipeNutrition::class.java),
                completion,"UNKNOWN",confirmedLinkCount=links,completionVerified=false,
                portionPolicy=row.getString("portion_policy")?.let { mapper.readValue(it,PlannerPortionPolicy::class.java) })
        },account,id).groupBy({it.first},{it.second})
        return db.jdbc.query("""SELECT d.*,p.revision FROM plan_days d JOIN plans p USING(account_id,plan_id)
                WHERE d.account_id=? AND d.plan_id=? ORDER BY local_date""",
            { row,_ -> MealPlanDay(date=row.getObject("local_date",LocalDate::class.java),kind=row.getString("kind"),
                items=items[row.getObject("day_id")].orEmpty(),planId=id,revision=row.getLong("revision")) },account,id)
    }
}
