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
    fun start(caller: Access,key: UUID,input: MealPlanGenerationInput): MealPlanJob {
        val regen=input.mode==MealPlanGenerationInput.Mode.REGENERATE
        if (regen) require(input.confirmDiscardChanges==true && input.planId!=null && input.expectedRevision!=null)
        else require(input.confirmDiscardChanges==null && input.planId==null && input.expectedRevision==null)
        val command=commands.intent(caller.account,key,"generation",input)
        return request(caller.period,caller,command,input.planId,input.expectedRevision) ?: conflict("WEEK_NOT_DUE")
    }

    private fun request(period: PlanningPeriod,caller: Access?=null,command: PlannerCommands.Command?=null,
                        source: UUID?=null,expected: Long?=null): MealPlanJob? {
        val a=period.accountId
        fun receipt(): MealPlanJob? {
            caller?.check(clock.instant())
            return command?.let { commands.replay(it,MealPlanJob::class.java) }
        }
        jobs.synchronize(period,waiting=caller==null)
        val replay=db.forAccount(a) { listOfNotNull(receipt()) }.firstOrNull()
        if (replay!=null) return replay
        val calendar=sources.calendar(period)
        val zone=ZoneId.of(calendar.timezone)
        db.forAccount(a,true) { jobs.reschedule(period,zone,calendar.openDay) }
        fun window()=jobs.window(period,calendar.openDay,zone,source,expected)
        val selected=db.forAccount(a) { listOfNotNull(window()) }.firstOrNull() ?: return null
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
            if (clock.instant()>=until || clock.instant()>=calendar.closesAt.toInstant()) conflict("INPUT_CHANGED")
            if (window()!=selected) conflict("PLAN_CHANGED")
            val result=jobs.enqueue(period,selected).dto()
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
            val a=period.accountId
            if (period.covers(clock.instant())) request(period)
            else db.forAccount(a,true) {
                val current=jobs.active(a)
                if (current!=null && current["period_id"]==period.subscriptionPeriodId &&
                    (current["period_revision"] as Long)<=period.revision) jobs.close(a,true)
            }
        }.onFailure { db.metrics.counter("cookie.meal_planner.scheduler.failures").increment() }
    }
}
