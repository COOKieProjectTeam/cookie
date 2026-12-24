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
    private val provider: PlanningEntitlementProvider,private val sources: PlanningSources,
    private val settings: MealPlannerProperties,private val clock: Clock,
) {
    fun regenerate(caller: Access,key: UUID,id: UUID,input: MealPlanGenerationInput): MealPlanJob {
        require(input.confirmDiscardChanges && input.expectedRevision>0)
        val command=commands.intent(caller.account,key,"regenerate",listOf(id,input))
        return request(caller.period,caller,command,id,input.expectedRevision) ?: conflict("WEEK_NOT_DUE")
    }

    internal fun schedulePeriod(period: PlanningPeriod): MealPlanJob? {
        if (period.covers(clock.instant())) return request(period)
        jobs.withdraw(period)
        return null
    }

    private fun request(period: PlanningPeriod,caller: Access?=null,command: PlannerCommands.Command?=null,
                        source: UUID?=null,expected: Long?=null): MealPlanJob? {
        val a=period.accountId
        fun receipt(): MealPlanJob? {
            caller?.check(clock.instant())
            jobs.checkCurrent(period)
            return command?.let { commands.replay(it,MealPlanJob::class.java) }
        }
        if (caller==null) jobs.synchronize(period)
        val replay=db.forAccount(a) { listOfNotNull(receipt()) }.firstOrNull()
        if (replay!=null) return replay
        val calendar=try {
            sources.calendar(period)
        } catch (e: MealPlannerFailure) {
            // No zone yet. Leave the automatic cycle waiting without inventing a local date.
            if (caller==null && e.code=="PROFILE_INCOMPLETE") {
                jobs.synchronize(period,waiting=true)
                return null
            }
            throw e
        }
        val zone=ZoneId.of(calendar.timezone)
        db.forAccount(a,true) { jobs.reschedule(period,zone,calendar.lastStartedDay) }
        fun window()=jobs.window(period,calendar.lastStartedDay,zone,source,expected)
        val (prior,selected)=db.forAccount(a) {
            val saved=receipt()
            saved to if (saved==null) window() else null
        }
        if (prior!=null) return prior
        if (selected==null) return null
        val duty=selected.duty
        try {
            sources.context(period,duty,caller?.jwt).week()
        } catch (e: MealPlannerFailure) {
            if (caller==null && e.code in setOf("NO_CALORIE_GOAL","PROFILE_INCOMPLETE")) {
                db.forAccount(a,true) { if (window()==selected) jobs.period(period,selected,false) }
                return null
            }
            throw e
        }
        val until=sources.publication(period,duty)
        return db.forAccount(a,true) {
            receipt()?.let { return@forAccount it }
            if (clock.instant()>=until || clock.instant()>=calendar.nextBoundary) conflict("INPUT_CHANGED")
            val current = window()
            val result = when {
                current == selected -> jobs.enqueue(period,selected)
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
        val periods=runCatching { provider.periods() }.getOrElse {
            db.metrics.counter("cookie.meal_planner.scheduler.failures").increment()
            return
        }
        for (period in periods) runCatching {
            schedulePeriod(period)
        }.onFailure { db.metrics.counter("cookie.meal_planner.scheduler.failures").increment() }
    }
}
