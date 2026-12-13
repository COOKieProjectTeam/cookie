package com.cookie.meal_planner.persistence

import com.cookie.meal_planner.application.PlanningPeriod
import com.cookie.meal_planner.generated.model.*
import org.springframework.stereotype.Repository
import java.time.*

@Repository
class PlanRepository(private val db: MealPlannerDatabase, private val clock: Clock) {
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
}
