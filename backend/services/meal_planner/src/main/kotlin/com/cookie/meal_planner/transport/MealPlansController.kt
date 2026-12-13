package com.cookie.meal_planner.transport

import com.cookie.meal_planner.generated.api.MealPlanApi
import com.cookie.meal_planner.security.PlanningAccess
import com.cookie.meal_planner.persistence.*
import com.cookie.meal_planner.worker.PlanningScheduler
import com.cookie.meal_planner.messaging.PlannerNotifications
import com.cookie.meal_planner.generated.model.*
import java.util.UUID
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import java.time.LocalDate

@Controller
@ConditionalOnProperty(name=["cookie.meal-planner.mode"],havingValue="api",matchIfMissing=true)
internal class MealPlansController(
    private val checks: PlanAvailability,
    private val scheduler: PlanningScheduler, private val jobs: GenerationJobs,
    private val commands: PlannerCommands, private val notifications: PlannerNotifications,
    private val db: MealPlannerDatabase,
    private val access: PlanningAccess, private val plans: PlanRepository,
) : MealPlanApi {
    override fun getMealPlanByDate(date: LocalDate) = access.authenticate().let { caller ->
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
            access.transact(caller) { plans.calendar(caller.period, date) })
    }

    private fun <T:Any> respond(value:T, status:Int=200) =
        ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(value)

    override fun startMealPlanGeneration(idempotencyKey: UUID,mealPlanGenerationInput: MealPlanGenerationInput) =
        respond(scheduler.start(access.authenticate(),idempotencyKey,mealPlanGenerationInput),202)

    override fun getMealPlanGenerationStatus(jobId: UUID) = access.authenticate().let { caller ->
        respond(access.transact(caller) { jobs.job(caller.account,jobId).dto() })
    }

    override fun getMealPlan(planId: UUID) = access.authenticate().let { caller ->
        respond(checks.read(caller,planId))
    }

    override fun approveMealPlan(planId: UUID,idempotencyKey: UUID,plannerApproval: PlannerApproval) =
        access.authenticate().let { caller ->
            val account=caller.account
            val cmd=commands.intent(account,idempotencyKey,"approve",listOf(planId,plannerApproval))
            respond(access.transact(caller,true) {
                commands.replay(cmd,MealPlanMutationResult::class.java)?.let { return@transact it }
                val plan=plans.plan(caller.period,planId).week
                if (plannerApproval.expectedRevision!=plan.revision) conflict("PLAN_VERSION_CONFLICT")
                val next=if (plan.status=="DRAFT") jobs.revise(account,planId,"APPROVED","APPROVE") else plan.revision
                commands.save(cmd,MealPlanMutationResult(planId,next,"APPROVED"))
            })
        }

    override fun setMealPlanGenerationNotification(jobId: UUID,idempotencyKey: UUID,
                                                   generationNotificationInput: GenerationNotificationInput) =
        access.authenticate().let { caller ->
            val account=caller.account
            val enabled=generationNotificationInput.enabled
            val cmd=commands.intent(account,idempotencyKey,"notify",listOf(jobId,enabled))
            respond(access.transact(caller,true) {
                commands.replay(cmd,PlannerNotificationPreference::class.java)?.let { return@transact it }
                val job=jobs.job(account,jobId)
                if (job.week!=0 || job.state=="FAILED") conflict("NOTIFICATION_UNAVAILABLE")
                db.jdbc.update("UPDATE generation_jobs SET notify_ready=? WHERE account_id=? AND job_id=?",enabled,account,jobId)
                if (job.result!=null) {
                    val plan=plans.plan(caller.period,job.result).week
                    notifications.published(account,jobId,plan.startDate,java.time.ZoneId.of(plan.zoneId),true,enabled,
                        caller.period.validUntil,requireNotNull(job.completed),plan.status=="APPROVED")
                }
                commands.save(cmd,PlannerNotificationPreference(jobId,enabled))
            })
        }
}
