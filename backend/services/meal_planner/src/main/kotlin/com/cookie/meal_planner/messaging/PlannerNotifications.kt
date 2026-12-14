package com.cookie.meal_planner.messaging

import com.cookie.meal_planner.config.MealPlannerProperties
import com.cookie.meal_planner.domain.PlanningCalendar
import com.cookie.meal_planner.persistence.MealPlannerDatabase
import com.cookie.platform.messaging.EventEnvelope
import com.cookie.platform.messaging.ExponentialRetryDelay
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
        val envelope = EventEnvelope(id,INTENT_EVENT,1,clock.instant(),"meal_planner","notification_intent",
            row["intent_id"].toString(),mapper.valueToTree(payload),row["revision"] as Long,job,job)
        sql.update("""INSERT INTO outbox_events(account_id,event_id,intent_id,revision,envelope)
            VALUES(?,?,?,?,?::jsonb)""",account,id,row["intent_id"],row["revision"],mapper.writeValueAsString(envelope))
    }
}

private const val INTENT_EVENT = "meal.plan.notification.changed"

@Component
class PlannerOutboxPublisher(
    private val db: MealPlannerDatabase,private val broker: MealPlannerBroker,private val settings: MealPlannerProperties,
) {
    private val retry = ExponentialRetryDelay()
    private val failures = db.metrics.counter("cookie.meal_planner.outbox.failures")
    private val recoveryFailures = db.metrics.counter("cookie.meal_planner.outbox.recovery.failures")

    private fun claim(token: UUID) = db.transact {
        db.jdbc.execute("SELECT pg_advisory_xact_lock_shared(91,3)")
        val safe=db.deliverySafe()
        db.jdbc.queryForList("""UPDATE outbox_events SET lease_token=?,lease_until=clock_timestamp()+interval '30 seconds',
            attempts=attempts+1 WHERE event_id=(SELECT event_id FROM outbox_events
                WHERE published_at IS NULL AND next_attempt_at<=statement_timestamp()
                AND (lease_until IS NULL OR lease_until<statement_timestamp())
                AND (? OR envelope#>>'{payload,active}'='false')
                ORDER BY next_attempt_at,created_at FOR UPDATE SKIP LOCKED LIMIT 1)
            RETURNING event_id,envelope::text,attempts""",token,safe)
    }.singleOrNull()

    @Scheduled(fixedDelay=200)
    fun poll() {
        if (!settings.messagingEnabled || (!settings.combined && settings.mode!="publisher")) return
        repeat(20) {
            if (Thread.currentThread().isInterrupted) return
            val token = UUID.randomUUID()
            val row=claim(token) ?: return
            val id=row["event_id"] as UUID
            val success = try {
                val options=PublishOptions.builder().messageId(id.toString()).expectedStream(MealPlannerBroker.STREAM).build()
                val ack=broker.connection().jetStream().publish("cookie.events.$INTENT_EVENT.v1",
                    (row["envelope"] as String).toByteArray(),options)
                check(ack.stream==MealPlannerBroker.STREAM)
                true
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (_: Exception) {
                failures.increment()
                false
            }
            val delay=if (success) 0L else retry.delay((row["attempts"] as Int).toLong()).toMillis()
            try {
                val updated=db.jdbc.update("""UPDATE outbox_events SET published_at=CASE WHEN ? THEN clock_timestamp() END,
                    next_attempt_at=clock_timestamp()+? * interval '1 millisecond',lease_token=NULL,lease_until=NULL
                    WHERE event_id=? AND lease_token=?""",success,delay,id,token)
                if (updated!=1) recoveryFailures.increment()
            } catch (_: org.springframework.dao.DataAccessException) {
                // Leave the lease intact. Its successor will publish with the same message ID.
                recoveryFailures.increment()
            }
        }
    }
}
