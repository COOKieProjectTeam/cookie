package com.cookie.meal_planner.worker

import com.cookie.meal_planner.MealPlannerFailure
import com.cookie.meal_planner.application.*
import com.cookie.meal_planner.config.MealPlannerProperties
import com.cookie.meal_planner.generated.model.*
import com.cookie.meal_planner.integration.*
import com.cookie.meal_planner.persistence.*
import com.cookie.meal_planner.security.Access
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.*
import java.util.UUID

@Component
class PlanningScheduler(
    private val db: MealPlannerDatabase,private val jobs: GenerationJobs,private val commands: PlannerCommands,
    private val projection: ProAccessProjection,private val sources: PlanningSources,
    private val settings: MealPlannerProperties,private val clock: Clock,
) {
    fun regenerate(caller: Access,key: UUID,id: UUID,input: MealPlanGenerationInput): MealPlanJob {
        require(input.confirmDiscardChanges && input.expectedRevision>0)
        val command=commands.intent(caller.account,key,"regenerate",listOf(id,input))
        return request(caller.period,caller,command,id,input.expectedRevision) ?: conflict("WEEK_NOT_DUE")
    }

    internal fun schedulePeriod(period: PlanningPeriod): MealPlanJob? =
        if (period.covers(clock.instant())) request(period) else null

    private fun request(period: PlanningPeriod,caller: Access?=null,command: PlannerCommands.Command?=null,
                        source: UUID?=null,expected: Long?=null): MealPlanJob? {
        val a=period.accountId
        fun receipt(): MealPlanJob? {
            caller?.check(clock.instant())
            jobs.checkCurrent(period)
            return command?.let { commands.replay(it,MealPlanJob::class.java) }
        }
        val (replay,signal)=db.forAccount(a) { receipt() to db.calendarSignal(a) }
        if (replay!=null) return replay
        val calendar=try {
            sources.calendar(period)
        } catch (e: MealPlannerFailure) {
            // No zone yet. Leave the automatic cycle waiting without inventing a local date.
            if (caller==null && e.code=="PROFILE_INCOMPLETE") {
                db.forAccount(a,true) { jobs.waitForProfile(period) }
                return null
            }
            throw e
        }
        fun checkCalendar() {
            if (clock.instant()>=calendar.nextBoundary || db.calendarSignal(a)!=signal) conflict("INPUT_CHANGED")
        }
        val zone=ZoneId.of(calendar.timezone)
        fun window(proposal: Duty? = null) = jobs.window(period,calendar.lastStartedDay,zone,source,expected,proposal)
        val (prior,selected)=db.forAccount(a,true) {
            val saved=receipt()
            if (saved!=null) return@forAccount saved to null
            checkCalendar()
            jobs.reschedule(period,zone,calendar.lastStartedDay)
            val candidate=window()
            if (candidate == null && source == null) {
                val next = jobs.active(a)?.get("next_due_at") as? java.sql.Timestamp
                if (next != null && next.toInstant()>clock.instant()) db.wakeAt(a,calendar.nextCheck(next.toInstant()))
            }
            null to candidate
        }
        if (prior!=null) return prior
        if (selected==null) return null
        val duty=selected.duty
        try {
            sources.context(period,duty,caller?.jwt).week()
        } catch (e: MealPlannerFailure) {
            if (caller==null && e.code in setOf("NO_CALORIE_GOAL","PROFILE_INCOMPLETE")) {
                db.forAccount(a,true) {
                    jobs.checkCurrent(period)
                    checkCalendar()
                    if (window(duty)==selected) jobs.period(period,selected,false)
                }
                return null
            }
            throw e
        }
        val until=sources.publication(period,duty)
        return db.forAccount(a,true) {
            receipt()?.let { return@forAccount it }
            checkCalendar()
            if (clock.instant()>=until) conflict("INPUT_CHANGED")
            val current = window(duty)
            val result = when {
                current == selected -> jobs.enqueue(period,selected).also {
                    if (source == null) db.wakeAt(a,calendar.nextCheck(duty.weekStart.atStartOfDay(zone).toInstant()))
                }
                current != null && current.copy(duty=duty)==selected && current.duty.weekStart==duty.weekStart -> {
                    // A concurrent preflight won the account lock. Only join an already persisted job.
                    val winner=jobs.job(a,current.duty.jobId)
                    if (winner.state !in setOf("PENDING","RUNNING")) conflict("PLAN_CHANGED")
                    winner
                }
                current == null && source == null -> {
                    // Another worker may publish this exact job while the scheduler waits for the grant.
                    val finished = jobs.job(a,duty.jobId)
                    val active = jobs.active(a)
                    if (finished.duty != duty || finished.kind != selected.kind || finished.week != selected.week ||
                        finished.state != "COMPLETED" || active?.get("cycle_id") != duty.cycleId ||
                        active["period_revision"] != period.revision || active["period_id"] != period.subscriptionPeriodId)
                        conflict("PLAN_CHANGED")
                    finished
                }
                else -> conflict("PLAN_CHANGED")
            }.dto()
            command?.let { commands.save(it,result) } ?: result
        }
    }

    @Scheduled(fixedDelay=30000)
    fun schedule() {
        if ((!settings.combined && settings.mode!="worker") || settings.fixtureOrigin.isBlank()) return
        val accounts=runCatching { projection.dueAccounts() }.getOrElse {
            db.metrics.counter("cookie.meal_planner.scheduler.failures").increment()
            return
        }
        for (account in accounts) runCatching {
            projection.claimDue(account)?.let { schedulePeriod(it) }
        }.onFailure { db.metrics.counter("cookie.meal_planner.scheduler.failures").increment() }
    }
}
