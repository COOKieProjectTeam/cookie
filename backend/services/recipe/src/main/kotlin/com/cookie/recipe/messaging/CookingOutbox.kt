package com.cookie.recipe.messaging

import com.cookie.platform.messaging.EventEnvelope
import com.cookie.recipe.Document
import com.cookie.recipe.config.RecipeProperties
import com.cookie.recipe.domain.Output
import com.cookie.recipe.node
import com.cookie.recipe.persistence.RecipeDatabase
import io.nats.client.impl.Headers
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit

/** Called only in the session transaction. Corrections carry the original completion instant. */
internal fun RecipeDatabase.enqueueCooking(
    mapper: ObjectMapper, user: UUID, cook: UUID, session: Document,
): Document {
    val id = session.getValue("sessionId") as UUID
    val version = session.getValue("version") as Long
    val payload = buildMap {
        put("accountId",user)
        put("plannedCookId",cook)
        put("sessionId",id)
        put("version",version)
        put("status",session.getValue("status"))
        session["completedAt"]?.let { put("completedAt",it) }
        (session["actualYield"] as? Output)?.let { put("actualYield",it.value) }
    }
    val event = EventEnvelope(UUID.randomUUID(),CookingOutbox.TYPE,1,Instant.now(),"recipe",
        "cooking_session",id.toString(),mapper.node(payload),version)
    jdbc.update("""INSERT INTO outbox_events(event_id,account_id,session_id,version,envelope)
        VALUES (?,?,?,?,?::jsonb)""",event.eventId,user,id,version,mapper.writeValueAsString(event))
    return session
}

@Component
@ConditionalOnProperty(name=["cookie.recipe.mode"],havingValue="api",matchIfMissing=true)
class CookingOutbox(private val db: RecipeDatabase, private val broker: RecipeBroker, private val settings: RecipeProperties) {
    companion object {
        const val TYPE = "recipe.cooking_session.changed"
        const val SUBJECT = "cookie.events.$TYPE.v1"
    }

    internal data class Claim(val id: UUID, val token: UUID, val attempts: Int)

    internal fun claim(): List<Claim> = db.jdbc.query("""
        WITH due AS (
          SELECT event_id FROM outbox_events
          WHERE published_at IS NULL AND available_at<=statement_timestamp()
            AND (claimed_until IS NULL OR claimed_until<=statement_timestamp())
          ORDER BY available_at,event_id LIMIT 20 FOR UPDATE SKIP LOCKED
        ) UPDATE outbox_events o SET claim_id=?,claimed_until=clock_timestamp()+interval '30 seconds',attempts=attempts+1
          FROM due WHERE o.event_id=due.event_id RETURNING o.event_id,o.claim_id,o.attempts
    """, { row,_ -> Claim(row.getObject(1,UUID::class.java),row.getObject(2,UUID::class.java),
        row.getInt(3)) },UUID.randomUUID())

    // Fetch the payload at handoff, never from an old batch. A deletion or lost lease
    // invalidates queued work. Planner checks its own tombstone for in-flight deliveries.
    internal fun payload(c: Claim): String? = db.jdbc.queryForList("""SELECT envelope::text FROM outbox_events o
        WHERE event_id=? AND claim_id=? AND published_at IS NULL AND claimed_until>clock_timestamp()
          AND NOT EXISTS (SELECT FROM account_tombstones t WHERE t.account_id=o.account_id)""",
        String::class.java,c.id,c.token).singleOrNull()

    internal fun complete(c: Claim) = db.jdbc.update("""UPDATE outbox_events
        SET published_at=clock_timestamp(),claim_id=NULL,claimed_until=NULL,last_error=NULL
        WHERE event_id=? AND claim_id=? AND published_at IS NULL""",c.id,c.token)==1

    internal fun release(c: Claim) {
        db.metrics.counter("cookie.recipe.outbox.failure").increment()
        try {
            val cap = minOf(300000L,1000L shl minOf(c.attempts-1,9))
            val delay = ThreadLocalRandom.current().nextLong(maxOf(1000L,cap/2),cap+1)
            db.jdbc.update("""UPDATE outbox_events SET claim_id=NULL,claimed_until=NULL,last_error='DELIVERY_UNCONFIRMED',
                available_at=clock_timestamp()+(? * interval '1 millisecond')
                WHERE event_id=? AND claim_id=? AND published_at IS NULL""",delay,c.id,c.token)
        } catch (_: Exception) {
            db.metrics.counter("cookie.recipe.outbox.recovery.failure").increment()
            // The lease expires independently of this worker.
        }
    }

    @Scheduled(fixedDelay=500)
    fun dispatch() {
        if (settings.messagingEnabled) publishAvailable()
    }

    internal fun publishAvailable() {
        val batch = claim()
        if (batch.isEmpty()) return
        val js = try {
            broker.connection().jetStream()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return
        } catch (_: Exception) {
            batch.forEach(::release)
            return
        }
        val deadline = System.nanoTime()+Duration.ofSeconds(10).toNanos()
        val pending = batch.mapNotNull { c ->
            if (Thread.currentThread().isInterrupted) return
            try {
                val data = payload(c) ?: return@mapNotNull null
                if (System.nanoTime()>=deadline) {
                    release(c)
                    return@mapNotNull null
                }
                c to js.publishAsync(SUBJECT,Headers().add("Nats-Msg-Id",c.id.toString()),data.toByteArray())
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (_: Exception) {
                release(c)
                null
            }
        }
        for ((claim,ack) in pending) {
            if (Thread.currentThread().isInterrupted) return
            try {
                check(ack.get(maxOf(0L,deadline-System.nanoTime()),TimeUnit.NANOSECONDS).stream == RecipeBroker.STREAM)
                if (complete(claim)) db.metrics.counter("cookie.recipe.outbox.published").increment()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (_: Exception) {
                release(claim)
            }
        }
    }
}
