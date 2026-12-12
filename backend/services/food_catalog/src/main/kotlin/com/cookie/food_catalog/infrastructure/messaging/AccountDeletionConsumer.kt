package com.cookie.food_catalog.infrastructure.messaging

import com.cookie.food_catalog.configuration.FoodCatalogProperties
import com.cookie.food_catalog.security.AccountAccess
import com.cookie.platform.messaging.*
import io.micrometer.core.instrument.MeterRegistry
import io.nats.client.Connection
import io.nats.client.api.AckPolicy
import io.nats.client.api.DeliverPolicy
import jakarta.annotation.PreDestroy
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

private const val STREAM = "COOKIE_EVENTS"
private const val DURABLE = "food-catalog-account-deletion-v1"
private const val TYPE = "account.deletion.requested"
private const val SUBJECT = "cookie.events.account.deletion.requested.v1"
private class InvalidDeletion : RuntimeException()

@Component
class AccountDeletionConsumer(
    properties: FoodCatalogProperties, environment: Environment, private val db: AccountAccess,
    private val mapper: ObjectMapper, private val metrics: MeterRegistry,
) {
    private val local = environment.acceptsProfiles(Profiles.of("dev", "test"))
    private val settings = NatsConnectionSettings(properties.natsUrl, local, properties.natsCredentialsPath,
        properties.natsTruststorePath, properties.natsTruststorePassword).also { it.validate() }
    private val broker = NatsConnectionLifecycle(
        options = { settings.options("cookie-food-catalog", "_INBOX.cookie.food_catalog") },
        initialize = {
            if (local && properties.provisionLocalBroker) {
                val manager = it.jetStreamManagement()
                if (runCatching { manager.getConsumerInfo(STREAM, DURABLE) }.isFailure)
                    DevelopmentJetStreamTopology.ensure(it, STREAM, DURABLE, listOf(SUBJECT))
            }
        },
    )
    private val lag = metrics.gauge("cookie.catalog.deletion.pending", AtomicLong(-1))
    @Volatile private var lastVerified = 0L
    private val checkpoint = DeletionCheckpoint(
        properties.durableCreatedAt.takeIf(String::isNotEmpty)?.let(Instant::parse),
        if (local) null else Instant.parse(properties.durableVerifiedAt),
        if (local) 0L else properties.durableAckFloor,
    )
    private fun verified(): Connection {
        val connection = broker.connection()
        val info = connection.jetStreamManagement().getConsumerInfo(STREAM, DURABLE)
        val c = info.consumerConfiguration
        check(c.ackPolicy == AckPolicy.Explicit && c.deliverPolicy == DeliverPolicy.All &&
            c.filterSubjects.orEmpty().toSet() == setOf(SUBJECT) && c.ackWait == Duration.ofSeconds(60) &&
            c.maxAckPending == 100L && c.maxDeliver == -1L && c.deliverSubject == null)
        if (!checkpoint.observe(Instant.now(), info.creationTime.toInstant(), info.ackFloor.streamSequence)) {
            lastVerified = 0L
            error("Deletion position requires reconciliation")
        }
        lag.set(info.numPending + info.numAckPending)
        if (lag.get() == 0L) lastVerified = System.nanoTime()
        return connection
    }
    fun ready() = lastVerified != 0L && System.nanoTime() - lastVerified < 5_000_000_000L

    private data class Request(val id: UUID, val user: UUID, val deletion: UUID, val time: Instant)
    fun handle(subject: String, body: ByteArray) {
        val request = try {
            require(subject == SUBJECT && body.size <= 65_536)
            val e = mapper.readTree(body)
            val p = e.path("payload")
            fun uuid(s: String) = UUID.fromString(s).also { require(it.toString().equals(s, true)) }
            require(e.path("event_type").asString() == TYPE && e.path("producer").asString() == "identity")
            require(e.path("event_version").isIntegralNumber && e.path("event_version").asString() == "1")
            require(e.path("aggregate_type").asString() == "account")
            Instant.parse(e.path("occurred_at").asString())
            val account = uuid(p.path("accountId").asString())
            require(uuid(e.path("aggregate_id").asString()) == account)
            Request(uuid(e.path("event_id").asString()), account, uuid(p.path("deletionRequestId").asString()),
                Instant.parse(p.path("requestedAt").asString()))
        } catch (_: Exception) { throw InvalidDeletion() }
        db.tx.executeWithoutResult {
            db.lock(request.user)
            val inserted = db.jdbc.update(
                "INSERT INTO inbox_events(consumer_name,event_id,event_type) VALUES (?,?,?) ON CONFLICT DO NOTHING",
                DURABLE, request.id, TYPE)
            if (inserted == 0) metrics.counter("cookie.catalog.deletion.duplicate").increment()
            else db.jdbc.update(
                "INSERT INTO account_tombstones(user_id,deletion_request_id,deleted_at) VALUES (?,?,?) ON CONFLICT DO NOTHING",
                request.user, request.deletion, java.sql.Timestamp.from(request.time))
        }
    }

    private val runner = JetStreamPullConsumer(
        connection = ::verified, stream = STREAM, durable = DURABLE,
        handle = { handle(it.subject, it.data) },
        invalidReason = { if (it is InvalidDeletion) "invalid_deletion_envelope" else null },
        quarantine = { message, reason ->
            val hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(message.data))
            db.tx.executeWithoutResult {
                db.jdbc.update("""INSERT INTO message_quarantine(message_hash,subject,stream_sequence,reason)
                    VALUES (?,?,?,?) ON CONFLICT DO NOTHING""", hash, SUBJECT, message.metaData().streamSequence(), reason)
            }
        },
        processed = { metrics.counter("cookie.catalog.deletion.processed").increment() },
        quarantined = { metrics.counter("cookie.catalog.deletion.quarantined").increment() },
        failed = { lastVerified = 0L; metrics.counter("cookie.catalog.deletion.failed").increment() },
        recoveryFailed = { metrics.counter("cookie.catalog.deletion.recovery.failed").increment() },
    )
    @Scheduled(fixedDelay = 200) fun poll() = runner.poll()
    @PreDestroy fun close() = broker.close()
}

/** The operator attests continuity against the last known ACK and broker retention before launch.
 * A prolonged outage or rollback needs a new, independently checked position. */
internal class DeletionCheckpoint(
    private var created: Instant?,
    private var verifiedAt: Instant?,
    private var floor: Long,
) {
    private var blocked = false
    fun observe(now: Instant, creationTime: Instant, ack: Long): Boolean {
        val prior = verifiedAt
        if (blocked || (created != null && created != creationTime) || ack < floor ||
            (prior != null && (now < prior || now >= prior.plusSeconds(300)))) {
            blocked = true
            return false
        }
        created = creationTime
        verifiedAt = now
        floor = ack
        return true
    }
}
