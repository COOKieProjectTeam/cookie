package com.cookie.nutrition

import com.cookie.platform.messaging.ProgressSourceRequest
import io.micrometer.core.instrument.MeterRegistry
import io.nats.client.PullSubscribeOptions
import io.nats.client.JetStreamSubscription
import io.nats.client.api.ConsumerConfiguration
import io.nats.client.api.AckPolicy
import io.nats.client.impl.Headers
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicLong

@Component
class NutritionOutbox(private val jdbc: JdbcTemplate, private val nats: NatsJetStreamConnection,private val metrics: MeterRegistry) {
    private val pendingCount = AtomicLong()
    private val oldestSeconds = AtomicLong()
    private val oldestPhotoSeconds = AtomicLong()

    init {
        metrics.gauge("cookie.nutrition.outbox.pending", pendingCount)
        metrics.gauge("cookie.nutrition.outbox.oldest.age.seconds", oldestSeconds)
        metrics.gauge("cookie.nutrition.outbox.media.oldest.age.seconds", oldestPhotoSeconds)
    }

    @Scheduled(fixedDelay = 10000)
    fun refreshBacklog() {
        try {
            jdbc.query("""
                SELECT count(*), extract(epoch FROM now() - min(occurred_at)),
                       extract(epoch FROM now() - (min(occurred_at) FILTER
                           (WHERE subject='cookie.events.nutrition.media.attached.v1')))
                FROM outbox_events WHERE published_at IS NULL
            """, org.springframework.jdbc.core.RowCallbackHandler { row ->
                pendingCount.set(row.getLong(1))
                oldestSeconds.set(row.getLong(2).coerceAtLeast(0))
                oldestPhotoSeconds.set(row.getLong(3).coerceAtLeast(0))
            })
        } catch (_: org.springframework.dao.DataAccessException) {
            metrics.counter("cookie.nutrition.outbox.metrics.failure").increment()
        }
    }

    data class Claim(val id: UUID,val token: UUID,val subject: String,val body: String,val attempts: Int)
    private fun record(claim: Claim, outcome: String) {
        val type = claim.subject.removePrefix("cookie.events.").substringBeforeLast(".v")
            .takeIf { it in eventTypes } ?: "unknown"
        metrics.counter("cookie.nutrition.outbox.publish", "event.type", type, "outcome", outcome).increment()
    }

    private companion object {
        val eventTypes = setOf("nutrition.meal.created", "nutrition.meal.updated", "nutrition.meal.deleted",
            "nutrition.media.attached", "nutrition.day.changed", "nutrition.water.changed",
            "nutrition.progress_commit.recorded", "nutrition.progress_cut.confirmed", "nutrition.progress_fact.replayed")
    }

    fun claim(): List<Claim> = jdbc.query("""
        WITH selected AS (
          SELECT event_id FROM outbox_events WHERE published_at IS NULL AND available_at<=clock_timestamp()
          AND (claimed_until IS NULL OR claimed_until<=clock_timestamp())
          ORDER BY occurred_at,event_id FOR UPDATE SKIP LOCKED LIMIT 20
        ) UPDATE outbox_events o SET claim_id=?,claimed_until=clock_timestamp()+interval '30 seconds',attempts=attempts+1
        FROM selected s WHERE o.event_id=s.event_id RETURNING o.*
    """,{ rs,_ -> Claim(rs.getObject("event_id",UUID::class.java),rs.getObject("claim_id",UUID::class.java),rs.getString("subject"),rs.getString("envelope"),rs.getInt("attempts")) },UUID.randomUUID())
    fun complete(c: Claim): Boolean = jdbc.update("UPDATE outbox_events SET published_at=clock_timestamp(),claim_id=NULL,claimed_until=NULL WHERE event_id=? AND claim_id=? AND published_at IS NULL",c.id,c.token)==1
    fun release(c: Claim) {
        val ceiling=minOf(300000L,1000L shl minOf((c.attempts-1).coerceAtLeast(0),9))
        val delay=if(ceiling==1000L) 1000 else ThreadLocalRandom.current().nextLong(ceiling/2,ceiling+1)
        jdbc.update("UPDATE outbox_events SET claim_id=NULL,claimed_until=NULL,available_at=clock_timestamp()+(? * interval '1 millisecond') WHERE event_id=? AND claim_id=? AND published_at IS NULL",delay,c.id,c.token)
    }
    @Scheduled(fixedDelayString="\${cookie.nutrition.outbox-delay:500}")
    fun publishAvailable() {
        if (Thread.currentThread().isInterrupted) return
        val claims = claim()
        if (claims.isEmpty()) return
        claims.forEach { record(it, "attempt") }
        // A cold broker outage costs one connection timeout, not one per lease.
        val stream = try {
            nats.jetStream()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return
        } catch (_: Exception) {
            for (claim in claims) {
                if (Thread.currentThread().isInterrupted) return
                failed(claim)
            }
            return
        }
        val pending=claims.mapNotNull { c ->
            if (Thread.currentThread().isInterrupted) return
            try { c to stream.publishAsync(c.subject,Headers().add("Nats-Msg-Id",c.id.toString()),c.body.toByteArray()) }
            catch (e: InterruptedException) { releaseSafely(c);Thread.currentThread().interrupt();return }
            catch (_: Exception) { failed(c);null }
        }
        val deadline=System.nanoTime()+Duration.ofSeconds(10).toNanos()
        pending.forEach { (c,future) ->
            if (Thread.currentThread().isInterrupted) return
            try {
                future.get((deadline-System.nanoTime()).coerceAtLeast(0),java.util.concurrent.TimeUnit.NANOSECONDS)
                if (complete(c)) {
                    metrics.counter("cookie.nutrition.outbox.published").increment()
                    record(c, "success")
                } else record(c, "stale")
            } catch (e: InterruptedException) {
                releaseSafely(c);Thread.currentThread().interrupt();return
            } catch (_: Exception) { failed(c) }
        }
    }
    private fun failed(claim: Claim) {
        releaseSafely(claim)
        metrics.counter("cookie.nutrition.outbox.failure").increment()
        record(claim, "failure")
    }

    private fun releaseSafely(c: Claim) {
        try { release(c) } catch (e: Exception) {
            metrics.counter("cookie.nutrition.outbox.recovery.failure").increment()
            if(e is InterruptedException) Thread.currentThread().interrupt()
            // The fenced claim remains durable and becomes eligible after its lease expires.
        }
    }
    @Scheduled(fixedDelay=60000)
    fun retain() {
        jdbc.update("DELETE FROM outbox_events WHERE event_id IN (SELECT event_id FROM outbox_events WHERE published_at<clock_timestamp()-interval '7 days' LIMIT 500)")
    }
}

@Component
class AccountDeletion(private val service: NutritionService,private val mapper: ObjectMapper) {
    // ISO parsers alone accept missing seconds, an empty fraction or 24:00.
    private val eventTime = Regex("""[0-9]{4}-[0-9]{2}-[0-9]{2}[Tt][0-9]{2}:[0-9]{2}:[0-9]{2}([.][0-9]{1,9})?([Zz]|[+-][0-9]{2}:[0-9]{2})""")

    private fun timestamp(node: tools.jackson.databind.JsonNode, field: String): java.time.OffsetDateTime {
        if (!eventTime.matches(service.snapshots.text(node, field, 64))) invalid()
        return service.snapshots.timestamp(node, field)
    }

    fun handle(subject: String,bytes: ByteArray): Boolean {
        val n=try { mapper.readTree(bytes) } catch (_: Exception) { invalid() }
        val s=service.snapshots
        val eventId=s.uuid(n,"event_id")
        if(subject!="cookie.events.account.deletion.requested.v1" || s.text(n,"event_type")!="account.deletion.requested" || s.text(n,"producer")!="identity" || !n.path("event_version").isIntegralNumber || !n.path("event_version").canConvertToInt() || n.path("event_version").intValue()!=1) invalid()
        if (timestamp(n, "occurred_at").offset != java.time.ZoneOffset.UTC) invalid()
        val payload=n.path("payload");val user=s.uuid(payload,"accountId");val requestId=s.uuid(payload,"deletionRequestId")
        if (s.text(n, "aggregate_type") != "account" || s.uuid(n, "aggregate_id") != user) invalid()
        val at = timestamp(payload, "requestedAt").toInstant()
        return checkNotNull(service.tx.execute {
            service.lock(user)
            if(service.jdbc.update("INSERT INTO inbox_events(event_id) VALUES (?) ON CONFLICT DO NOTHING",eventId)==0) return@execute false
            service.jdbc.update("INSERT INTO account_tombstones(user_id,deletion_request_id,deleted_at) VALUES (?,?,?) ON CONFLICT DO NOTHING",user,requestId,java.sql.Timestamp.from(at))
            listOf("meals","water_entries","saved_dishes","day_versions","outbox_events","progress_source_accounts").forEach { table -> service.jdbc.update("DELETE FROM $table WHERE user_id=?",user) }
            true
        })
    }

    fun handleProgress(subject: String, data: ByteArray) = service.handleProgressRequest(subject, data)
}

@Component
class DeletionConsumer(private val nats: NatsJetStreamConnection,private val handler: AccountDeletion,
    private val jdbc: JdbcTemplate,private val metrics: MeterRegistry,environment: Environment) {
    private val local=environment.acceptsProfiles(Profiles.of("dev","test"))
    private var subscription: JetStreamSubscription?=null
    private val pending = AtomicLong()
    init { metrics.gauge("cookie.nutrition.consumer.pending", pending) }
    @Scheduled(fixedDelayString="\${cookie.nutrition.consumer-delay:500}")
    @Synchronized fun poll() {
        if (Thread.currentThread().isInterrupted) return
        try {
            val sub=subscription?.takeIf { it.isActive } ?: run {
                val connection=nats.connected()
                if(local) connection.jetStreamManagement().addOrUpdateConsumer(NatsJetStreamConnection.STREAM_NAME,
                    ConsumerConfiguration.builder().durable("nutrition-account-deletion-v1").filterSubjects(SUBJECTS).ackPolicy(AckPolicy.Explicit).ackWait(Duration.ofSeconds(30)).maxAckPending(20).build())
                connection.jetStream().subscribe(null,PullSubscribeOptions.bind(NatsJetStreamConnection.STREAM_NAME,"nutrition-account-deletion-v1")).also { subscription=it }
            }
            for(message in sub.fetch(20,Duration.ofMillis(200))) {
                if (Thread.currentThread().isInterrupted) return
                consume(message)
            }
        } catch (e: InterruptedException) { Thread.currentThread().interrupt() }
        catch (_: Exception) { metrics.counter("cookie.nutrition.consumer.failure").increment() }
    }
    internal fun consume(message: io.nats.client.Message) {
        try {
            try {
                val metadata = message.metaData()
                pending.set(metadata.pendingCount())
                if (metadata.deliveredCount() > 1) metrics.counter("cookie.nutrition.consumer.redelivered").increment()
                val fresh = if (message.subject == SUBJECT) handler.handle(message.subject,message.data)
                    else handler.handleProgress(message.subject,message.data)
                metrics.counter(if (fresh) "cookie.nutrition.consumer.processed" else "cookie.nutrition.consumer.duplicate").increment()
                message.ackSync(Duration.ofSeconds(2))
            }
            catch (e: NutritionFailure) {
                if(e.status!=400) throw e
                // Rejection must commit before TERM; otherwise leave this message for redelivery.
                jdbc.update("INSERT INTO rejected_events(stream_sequence,reason) VALUES (?,?) ON CONFLICT DO NOTHING",message.metaData().streamSequence(),e.code)
                message.term();metrics.counter("cookie.nutrition.consumer.rejected").increment()
            } catch (e: InterruptedException) { throw e }
            catch (_: Exception) { message.nakWithDelay(Duration.ofSeconds(5));metrics.counter("cookie.nutrition.consumer.retry").increment() }
        } catch (e: InterruptedException) { Thread.currentThread().interrupt() }
        catch (_: Exception) {
            // Recovery itself failed. Do not ACK/TERM or abort independent fetched messages.
            metrics.counter("cookie.nutrition.consumer.recovery.failure").increment()
        }
    }
    companion object {
        const val SUBJECT="cookie.events.account.deletion.requested.v1"
        val SUBJECTS = listOf(SUBJECT) + ProgressSourceRequest.subjects("nutrition")
    }
}
