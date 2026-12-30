package com.cookie.meal_planner.persistence

import com.cookie.meal_planner.application.PlanningPeriod
import com.cookie.meal_planner.domain.*
import com.cookie.meal_planner.integration.*
import com.cookie.meal_planner.messaging.PlannerNotifications
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.sql.Timestamp
import java.time.*
import java.util.UUID

@Component
class PlanPublisher(
    private val preferences: PlannerPreferences,
    private val db: MealPlannerDatabase,private val jobs: GenerationJobs,private val notifications: PlannerNotifications,
    private val mapper: ObjectMapper,private val clock: Clock,private val allocations: PlanAllocations,
) {
    private val sql get()=db.jdbc
    private fun json(value: Any) = mapper.writeValueAsString(value)

    fun publish(claim: Job, context: PlannerContext, pool: Pool, exact: VerifiedWeek,
                period: PlanningPeriod, validUntil: Instant, signal: Long): UUID {
        val a = claim.account
        val week = context.week()
        val start = claim.duty.weekStart
        val menu = exact.menu
        require(context.accountId==a && period.accountId==a && context.days.first().localDate==start &&
            context.days.last().localDate==claim.duty.weekEnd && PlanValidator.valid(week,menu))
        // Keep version-one snapshots readable across a rollback. The compact goal is HTTP-only.
        val publishedDays=context.days.map { it.copy(targets=context.targetsFor(it)) }
        val snapshot=context.copy(user=context.user.copy(goal=null,days=publishedDays))
        val inputs=json(pool.cards.values.map { it.snapshot(mapper) })
        return db.forAccount(a,true) {
            jobs.checkCurrent(period)
            if (db.calendarSignal(a)!=signal) conflict("INPUT_CHANGED")
            preferences.checkRevision(a,context.preferences.revision)
            val current=jobs.active(a)
            if (current?.get("cycle_id")!=claim.duty.cycleId || current["status"]!="ACTIVE" ||
                current["period_revision"]!=period.revision || current["period_id"]!=period.subscriptionPeriodId)
                conflict("INPUT_CHANGED")
            if (sql.queryForList("""SELECT job_id FROM generation_jobs WHERE account_id=? AND job_id=?
                AND state='RUNNING' AND fencing_token=? AND lease_until>clock_timestamp() FOR UPDATE""",
                    a,claim.id,claim.fence).isEmpty()) conflict("STALE_LEASE")
            val fresh = jobs.job(a,claim.id)
            val zone=ZoneId.of(context.calendar.timezone)
            val today=context.calendar.lastStartedDay
            if (start<=today || clock.instant()>=context.calendar.nextBoundary) conflict("MISSED_WEEK")
            if (claim.source!=null) {
                jobs.regeneration(a,claim.source,requireNotNull(claim.sourceRevision),today)
                jobs.revise(a,claim.source,"ARCHIVED","REGENERATE")
            }
            val plan = UUID.randomUUID()
            sql.update("""INSERT INTO generation_inputs VALUES(?,?,?,?,?,1,?::jsonb,?::jsonb)""",
                a,claim.id,claim.fence,context.contextDigest,pool.revision,json(snapshot),inputs)
            sql.update("""INSERT INTO plans(account_id,plan_id,cycle_id,week_index,start_date,end_date,status,revision,
                    context_digest,recipe_revision) VALUES(?,?,?,?,?,?,'PUBLISHED',1,?,?)""",
                a,plan,claim.duty.cycleId,claim.week,start,claim.duty.weekEnd,context.contextDigest,pool.revision)
            sql.update("INSERT INTO plan_revisions VALUES(?,?,1,?,?)",a,plan,claim.kind,WeeklySolver.VERSION)
            val days = publishedDays.mapIndexed { i, day ->
                val id=UUID.randomUUID()
                val kind=if (day.travelSkipped) "TRAVEL_SKIPPED" else "ORDINARY"
                sql.update("INSERT INTO plan_days VALUES(?,?,?,?,?,?,?,?::jsonb)",a,plan,id,start,day.localDate,i,kind,
                    day.targets?.let(::json))
                sql.update("INSERT INTO active_plan_dates VALUES(?,?,?,?)",a,day.localDate,plan,id)
                id
            }
            for (pattern in menu.cooks) {
                val id=UUID.randomUUID()
                val card=pattern.candidate
                val raw=pool.cards.getValue(card.digest)
                val details=exact.snapshots.getValue(card.digest)
                require(details.selection==raw.selection && details.requestedServings==pattern.requestedServings)
                allocations.cook(a,plan,id,id,raw,details)
                for (allocation in pattern.allocations) {
                    val slot=allocation.slot
                    allocations.item(a,plan,days[slot.day],UUID.randomUUID(),id,raw,slot.meal,
                        week.template.indexOf(slot.meal),allocation.halves)
                }
            }
            val now=clock.instant()
            if (now>=validUntil || !period.covers(now)) conflict("ENTITLEMENT_EXPIRED")
            if (now>=context.calendar.nextBoundary) conflict("INPUT_CHANGED")
            val done=sql.update("""UPDATE generation_jobs SET state='COMPLETED',phase='PUBLISH',lease_until=NULL,
                result_plan_id=?,result_revision=1,completed_at=?,error_code=NULL,retryable=false
                WHERE job_id=? AND account_id=? AND state='RUNNING' AND fencing_token=? AND lease_until>clock_timestamp()""",
                plan,Timestamp.from(now),claim.id,a,claim.fence)
            if (done!=1) conflict("STALE_LEASE")
            val next=PlanningCalendar.next(start,zone)
            sql.update("""UPDATE planning_cycles SET zone_id=?,next_due_at=?,version=version+1
                WHERE account_id=? AND cycle_id=? AND (zone_id<>? OR next_due_at IS DISTINCT FROM ?)""",
                zone.id,Timestamp.from(next),a,claim.duty.cycleId,zone.id,Timestamp.from(next))
            db.wakeAt(a,context.calendar.nextCheck(next))
            notifications.resolved(a,claim.id)
            notifications.published(a,claim.id,start,zone,claim.week==0,fresh.notify,period.validUntil,now)
            sql.execute("SET CONSTRAINTS ALL IMMEDIATE")
            if (clock.instant()>=context.calendar.nextBoundary) conflict("INPUT_CHANGED")
            if (clock.instant()>=validUntil || !period.covers(clock.instant())) conflict("ENTITLEMENT_EXPIRED")
            plan
        }
    }
}
