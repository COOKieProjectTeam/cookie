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
    private val nutrition: com.cookie.meal_planner.application.NutritionPlanningPort?,
    private val checks: PlanAvailability,
    private val scheduler: PlanningScheduler, private val jobs: GenerationJobs,
    private val commands: PlannerCommands, private val notifications: PlannerNotifications,
    private val db: MealPlannerDatabase,
    private val access: PlanningAccess, private val plans: PlanRepository,
) : MealPlanApi {
    override fun listMealPlans(from: LocalDate,to: LocalDate): ResponseEntity<MealPlanCalendarResult> {
        val caller=access.authenticate()
        val span=to.toEpochDay()-from.toEpochDay()
        require(from.year in 1..9999 && to.year in 1..9999 && span in 0L..30L)
        val index=access.transact(caller) { plans.calendar(caller.period,from,to) }
        val menus=index.weeks.map { week ->
            val menu=checks.read(caller,week.planId)
            val days=menu.days.filter { it.date in from..to }
            val cooks=days.flatMap { it.items }.mapTo(mutableSetOf()) { it.plannedCookId }
            menu.copy(days=days,cooks=menu.cooks.filter { it.plannedCookId in cooks })
        }
        val covered=menus.flatMap { it.days }.mapTo(mutableSetOf()) { it.date }
        val missing=(0L..span).map(from::plusDays).filterNot(covered::contains).map { date ->
            val job=index.jobs.singleOrNull { date in it.weekStart..it.weekEnd }
            val reason=when {
                job!=null -> job.errorCode
                index.waiting!=null && index.waiting.anchor==null -> "PROFILE_INCOMPLETE"
                index.waiting?.anchor?.let { date in it..it.plusDays(6) }==true -> "WAITING_FOR_INPUT"
                else -> "NO_PLAN"
            }
            UnplannedDay(date=date,jobId=job?.jobId,status=job?.status?.value,reason=reason)
        }
        return respond(access.transact(caller) {
            if (plans.calendar(caller.period,from,to)!=index) conflict("PLAN_CHANGED")
            MealPlanCalendarResult(from=from,to=to,accessUntil=caller.period.validUntil.atOffset(java.time.ZoneOffset.UTC),
                plans=menus,missingDays=missing,jobs=index.jobs,recalculationAvailable=nutrition!=null)
        })
    }

    private fun <T:Any> respond(value:T, status:Int=200) =
        ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(value)

    override fun regenerateMealPlan(planId: UUID,idempotencyKey: UUID,mealPlanGenerationInput: MealPlanGenerationInput) =
        respond(scheduler.regenerate(access.authenticate(),idempotencyKey,planId,mealPlanGenerationInput),202)

    override fun getMealPlanGenerationStatus(jobId: UUID) = access.authenticate().let { caller ->
        respond(access.transact(caller) { jobs.job(caller.account,jobId).dto() })
    }

    override fun approveMealPlan(planId: UUID,idempotencyKey: UUID,plannerApproval: PlannerApproval) =
        access.authenticate().let { caller ->
            val account=caller.account
            val cmd=commands.intent(account,idempotencyKey,"approve",listOf(planId,plannerApproval))
            respond(access.transact(caller,true) {
                commands.replay(cmd,MealPlanMutationResult::class.java)?.let { return@transact it }
                val plan=plans.week(caller.period,planId)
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
                    val plan=plans.week(caller.period,job.result)
                    notifications.published(account,jobId,plan.startDate,java.time.ZoneId.of(plan.zoneId),true,enabled,
                        caller.period.validUntil,requireNotNull(job.completed),plan.status=="APPROVED")
                }
                commands.save(cmd,PlannerNotificationPreference(jobId,enabled))
            })
        }
}
