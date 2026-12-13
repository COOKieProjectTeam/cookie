package com.cookie.meal_planner.messaging

import com.cookie.meal_planner.config.MealPlannerProperties
import com.cookie.meal_planner.domain.PlanningCalendar
import com.cookie.meal_planner.persistence.MealPlannerDatabase
import io.nats.client.PublishOptions
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.sql.Timestamp
import java.time.*
import java.util.UUID

/** Mutate only from an account-locked transaction. Both activation and cancellation are full snapshots. */
@Component
class PlannerNotifications(private val db: MealPlannerDatabase,private val mapper: ObjectMapper,private val clock: Clock) {
    private val sql get()=db.jdbc

    fun published(account: UUID,job: UUID,start: LocalDate,zone: ZoneId,first: Boolean,optIn: Boolean,
                  until: Instant,ready: Instant,approved: Boolean=false) {
        val expires = minOf(until,start.atStartOfDay(zone).toInstant())
        if (!first || optIn) {
            val kind = if (first) "FIRST_PLAN_READY" else "NEXT_PLAN_READY"
            set(account,job,kind,ready,minOf(until,start.plusDays(1).atStartOfDay(zone).toInstant()),true)
        } else cancel(account,job,"FIRST_PLAN_READY")
        val reminder = PlanningCalendar.reminder(start,zone,ready)
        if (!approved && reminder!=null && reminder<expires)
            set(account,job,"PLAN_APPROVAL_REMINDER",reminder,expires,true)
        else cancel(account,job,"PLAN_APPROVAL_REMINDER")
    }

    fun failed(account: UUID,job: UUID,until: Instant) {
        val repeated=sql.queryForObject("""SELECT EXISTS(SELECT 1 FROM notification_intents n
            JOIN generation_jobs j USING(account_id,job_id) JOIN generation_jobs latest
              ON latest.account_id=j.account_id AND latest.cycle_id=j.cycle_id AND latest.week_index=j.week_index
              AND latest.error_code=j.error_code
            WHERE n.account_id=? AND latest.job_id=? AND n.kind='PLAN_GENERATION_FAILED')""",
            Boolean::class.java,account,job)
        if (repeated==true) return
        val now = clock.instant()
        set(account,job,"PLAN_GENERATION_FAILED",now,minOf(now.plusSeconds(86400),until),true)
    }

    fun resolved(account: UUID,job: UUID) {
        sql.queryForList("""SELECT j.job_id FROM generation_jobs j JOIN generation_jobs done
            USING(account_id,cycle_id,week_index) WHERE j.account_id=? AND done.job_id=? AND j.state='FAILED'""",
            UUID::class.java,account,job).forEach { cancel(account,it,"PLAN_GENERATION_FAILED") }
    }

    fun cancel(account: UUID,job: UUID?=null,kind: String?=null) {
        sql.queryForList("""SELECT job_id,kind,not_before,expires_at FROM notification_intents
            WHERE account_id=? AND active AND (?::uuid IS NULL OR job_id=?) AND (?::text IS NULL OR kind=?)""",
            account,job,job,kind,kind).forEach {
            set(account,it["job_id"] as UUID,it["kind"] as String,(it["not_before"] as Timestamp).toInstant(),
                (it["expires_at"] as Timestamp).toInstant(),false)
        }
    }

    private fun set(account: UUID,job: UUID,kind: String,from: Instant,until: Instant,active: Boolean) {
        if (from>=until) return
        val row = sql.queryForList("""INSERT INTO notification_intents AS n
            (account_id,intent_id,job_id,kind,cycle_key,revision,active,not_before,expires_at)
            VALUES(?,?,?,?,?,1,?,?,?) ON CONFLICT(account_id,job_id,kind) DO UPDATE SET
            revision=n.revision+1,active=excluded.active,not_before=excluded.not_before,expires_at=excluded.expires_at
            WHERE (n.active,n.not_before,n.expires_at) IS DISTINCT FROM
                (excluded.active,excluded.not_before,excluded.expires_at)
            RETURNING intent_id,revision,cycle_key""",account,UUID.randomUUID(),job,kind,job.toString(),active,
            Timestamp.from(from),Timestamp.from(until)).singleOrNull() ?: return
        val id = UUID.randomUUID()
        val payload = mapOf("userId" to account,"intentId" to row["intent_id"],"kind" to kind,
            "cycleKey" to row["cycle_key"],"notBefore" to from.toString(),"expiresAt" to until.toString(),"active" to active)
        val envelope = mapOf("event_id" to id,"event_type" to "meal.plan.notification.changed","event_version" to 1,
            "aggregate_type" to "notification_intent","aggregate_id" to row["intent_id"],
            "aggregate_version" to row["revision"],"producer" to "meal_planner","occurred_at" to clock.instant().toString(),
            "correlation_id" to job,"causation_id" to job,"payload" to payload)
        sql.update("""INSERT INTO outbox_events(account_id,event_id,intent_id,revision,envelope)
            VALUES(?,?,?,?,?::jsonb)""",account,id,row["intent_id"],row["revision"],mapper.writeValueAsString(envelope))
    }
}

@Component
class PlannerOutboxPublisher(
    private val db: MealPlannerDatabase,private val broker: MealPlannerBroker,private val settings: MealPlannerProperties,
) {
    @Scheduled(fixedDelay=200)
    fun poll() {
        if (!settings.messagingEnabled || (!settings.combined && settings.mode!="publisher")) return
        val sql = db.jdbc
        repeat(20) {
            val token = UUID.randomUUID()
            val row=sql.queryForList("""UPDATE outbox_events SET lease_token=?,lease_until=clock_timestamp()+interval '30 seconds',
                attempts=attempts+1 WHERE event_id=(SELECT event_id FROM outbox_events
                    WHERE published_at IS NULL AND next_attempt_at<=clock_timestamp()
                    AND (lease_until IS NULL OR lease_until<clock_timestamp())
                    ORDER BY next_attempt_at,created_at FOR UPDATE SKIP LOCKED LIMIT 1)
                RETURNING event_id,envelope::text""",token).singleOrNull() ?: return
            val id=row["event_id"] as UUID
            val success = runCatching {
                val options=PublishOptions.builder().messageId(id.toString()).expectedStream(MealPlannerBroker.STREAM).build()
                val ack=broker.connection().jetStream().publish("cookie.events.meal.plan.notification.changed.v1",
                    (row["envelope"] as String).toByteArray(),options)
                check(ack.stream==MealPlannerBroker.STREAM)
            }.isSuccess
            sql.update("""UPDATE outbox_events SET published_at=CASE WHEN ? THEN clock_timestamp() END,
                next_attempt_at=clock_timestamp()+interval '5 seconds',lease_token=NULL,lease_until=NULL
                WHERE event_id=? AND lease_token=?""",success,id,token)
            if (!success) { db.metrics.counter("cookie.meal_planner.outbox.failures").increment(); return }
        }
    }
}
