package com.cookie.meal_planner.persistence

import com.cookie.meal_planner.application.PlanningPeriod
import com.cookie.meal_planner.generated.model.WeekSettingsPatch
import com.cookie.meal_planner.transport.constrain
import com.cookie.meal_planner.domain.*
import com.cookie.meal_planner.integration.*
import com.cookie.meal_planner.messaging.PlannerNotifications
import com.cookie.user.client.generated.model.PlanningContext
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.sql.Timestamp
import java.time.*
import java.util.UUID

@Component
class PlanPublisher(
    private val db: MealPlannerDatabase,private val jobs: GenerationJobs,private val notifications: PlannerNotifications,
    private val mapper: ObjectMapper,private val clock: Clock,
) {
    private val sql get()=db.jdbc
    private fun json(value: Any) = mapper.writeValueAsString(value)

    fun settings(job: Job): WeekSettingsPatch? {
        val source=job.source ?: return null
        return db.forAccount(job.account) {
            sql.queryForList("""SELECT settings::text FROM plan_week_settings JOIN plans USING(account_id,plan_id)
                WHERE account_id=? AND plan_id=? AND revision=?""",String::class.java,job.account,source,job.sourceRevision)
                .map { mapper.readValue(requireNotNull(it),WeekSettingsPatch::class.java) }
        }.singleOrNull()
    }

    fun publish(claim: Job, context: PlanningContext, pool: Pool, exact: VerifiedWeek,
                period: PlanningPeriod, validUntil: Instant): UUID {
        val a = claim.account
        val patch = settings(claim)
        val week = context.week().constrain(patch)
        val start = claim.duty.weekStart
        val menu = exact.menu
        require(context.accountId==a && period.accountId==a && context.days.first().localDate==start &&
            context.days.last().localDate==claim.duty.weekEnd && PlanValidator.valid(week,menu))
        val inputs=json(pool.cards.values)
        return db.forAccount(a,true) {
            val current=jobs.active(a)
            if (current?.get("cycle_id")!=claim.duty.cycleId || current["status"]!="ACTIVE" ||
                current["period_revision"]!=period.revision || current["period_id"]!=period.subscriptionPeriodId)
                conflict("INPUT_CHANGED")
            if (sql.queryForList("""SELECT job_id FROM generation_jobs WHERE account_id=? AND job_id=?
                AND state='RUNNING' AND fencing_token=? AND lease_until>clock_timestamp() FOR UPDATE""",
                    a,claim.id,claim.fence).isEmpty()) conflict("STALE_LEASE")
            val fresh = jobs.job(a,claim.id)
            val zone=ZoneId.of(context.calendar.timezone)
            val today=context.calendar.openDay
            if (start<=today || clock.instant()>=context.calendar.closesAt.toInstant()) conflict("MISSED_WEEK")
            if (claim.source!=null) {
                jobs.regeneration(a,claim.source,requireNotNull(claim.sourceRevision),today)
                jobs.revise(a,claim.source,"ARCHIVED","REGENERATE")
            }
            val plan = UUID.randomUUID()
            sql.update("""INSERT INTO generation_inputs VALUES(?,?,?,?,?,1,?::jsonb,?::jsonb)""",
                a,claim.id,claim.fence,context.contextDigest,pool.revision,json(context),inputs)
            sql.update("""INSERT INTO plans(account_id,plan_id,cycle_id,week_index,start_date,end_date,status,revision,
                    context_digest,recipe_revision) VALUES(?,?,?,?,?,?,'DRAFT',1,?,?)""",
                a,plan,claim.duty.cycleId,claim.week,start,claim.duty.weekEnd,context.contextDigest,pool.revision)
            sql.update("INSERT INTO plan_revisions VALUES(?,?,1,?,?)",a,plan,claim.kind,WeeklySolver.VERSION)
            if (patch!=null) sql.update("""INSERT INTO plan_week_settings VALUES(?,?,1,?::jsonb)""",
                a,plan,json(patch.copy(expectedRevision=1)))
            val days = context.days.mapIndexed { i, day ->
                val id=UUID.randomUUID()
                val kind=when {
                    day.calendarState.value=="TRAVEL_SKIPPED" -> "TRAVEL_SKIPPED"
                    day.cheatDay -> "CHEAT_DAY"
                    else -> "ORDINARY"
                }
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
                val snapshot=mapOf("title" to raw.title,"candidate" to raw,"composition" to details)
                sql.update("""INSERT INTO planned_cooks(account_id,plan_id,planned_cook_id,purchase_family_id,
                    recipe_id,recipe_version,selection,selection_digest,review_digest,snapshot,base_servings,
                    requested_servings,serving_size,planned_unit,expected_yield,status)
                    VALUES(?,?,?,?,?,?,?::jsonb,?,?,?::jsonb,?,?,?,?,?,'PLANNED')""",a,plan,id,id,card.recipeId,
                    card.version,json(raw.selection),card.digest,card.review,json(snapshot),card.baseServings.toBigDecimal(),
                    pattern.requestedServings.toBigDecimal(),card.servingSize.toBigDecimal(),card.unit.name,
                    pattern.expectedYield.toBigDecimal())
                for (allocation in pattern.allocations) {
                    val slot=allocation.slot
                    val count=allocation.halves.toBigDecimal().divide(java.math.BigDecimal.TWO)
                    sql.update("""INSERT INTO plan_items(account_id,plan_id,plan_item_id,day_id,planned_cook_id,
                        meal_type,position,serving_size,planned_unit,serving_count,planned_amount,nutrition)
                        VALUES(?,?,?,?,?,?,?,?,?,?,?,?::jsonb)""",a,plan,UUID.randomUUID(),days[slot.day],id,
                        slot.meal.name,week.template.indexOf(slot.meal),card.servingSize.toBigDecimal(),card.unit.name,
                        count,card.amount(allocation.halves),json(raw.allocations.getValue(allocation.halves.toString())))
                }
            }
            val now=clock.instant()
            if (now>=validUntil || !period.covers(now)) conflict("ENTITLEMENT_EXPIRED")
            if (now>=context.calendar.closesAt.toInstant()) conflict("INPUT_CHANGED")
            val done=sql.update("""UPDATE generation_jobs SET state='COMPLETED',phase='PUBLISH',lease_until=NULL,
                result_plan_id=?,result_revision=1,completed_at=?,error_code=NULL,retryable=false
                WHERE job_id=? AND account_id=? AND state='RUNNING' AND fencing_token=? AND lease_until>clock_timestamp()""",
                plan,Timestamp.from(now),claim.id,a,claim.fence)
            if (done!=1) conflict("STALE_LEASE")
            notifications.resolved(a,claim.id)
            notifications.published(a,claim.id,start,zone,claim.week==0,fresh.notify,period.validUntil,now)
            sql.execute("SET CONSTRAINTS ALL IMMEDIATE")
            if (clock.instant()>=validUntil) conflict("ENTITLEMENT_EXPIRED")
            plan
        }
    }
}
