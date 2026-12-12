package com.cookie.media

import com.cookie.platform.messaging.DevelopmentJetStreamTopology
import com.cookie.platform.messaging.JetStreamPullConsumer
import com.cookie.platform.messaging.NatsConnectionLifecycle
import com.cookie.platform.messaging.NatsConnectionSettings
import io.micrometer.core.instrument.MeterRegistry
import io.nats.client.Connection
import io.nats.client.api.AckPolicy
import io.nats.client.api.DeliverPolicy
import jakarta.annotation.PreDestroy
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

internal class InvalidMediaEvent : RuntimeException()

@Component
internal class MediaInbox(
    private val jdbc: JdbcTemplate,
    private val tx: TransactionTemplate,
    private val media: MediaService,
    private val mapper: ObjectMapper,
) {
    fun receive(subject: String, data: ByteArray): Boolean {
        val event = try { mapper.readTree(data) } catch (_: tools.jackson.core.JacksonException) { throw InvalidMediaEvent() }
        val payload = event.path("payload")
        val id = event.uuid("event_id")
        event.timestamp("occurred_at")
        val version = event.path("event_version")
        if (!version.isIntegralNumber || !version.canConvertToInt() || version.intValue() != 1) throw InvalidMediaEvent()
        val type = event.path("event_type").asString("")
        if ("cookie.events.$type.v1" != subject) throw InvalidMediaEvent()
        val aggregate = event.uuid("aggregate_id")
        val producer = event.path("producer").asString("")
        val aggregateType = event.path("aggregate_type").asString("")
        return when (subject) {
            SUBJECT -> {
                val owner = payload.uuid("accountId")
                val request = payload.uuid("deletionRequestId")
                val at = payload.timestamp("requestedAt")
                if (producer != "identity" || aggregateType != "account" || aggregate != owner) throw InvalidMediaEvent()
                once(owner, id, type) {
                    jdbc.update("INSERT INTO account_tombstones VALUES (?,?,?) ON CONFLICT DO NOTHING", owner, request, at)
                    erase(jdbc, "owner_id=?", owner)
                }
            }
            ATTACHED -> {
                val owner = payload.uuid("userId")
                val purpose = payload.path("purpose").asString("")
                val items = payload.path("mediaIds")
                val revision = event.path("aggregate_version")
                if (!revision.isIntegralNumber || !revision.canConvertToInt() || revision.intValue() != 1) {
                    throw InvalidMediaEvent()
                }
                if (producer != "nutrition" || aggregateType != "media_attachment" || !items.isArray ||
                    purpose !in setOf("DISH_PHOTO","SAVED_DISH_PHOTO") || items.size() !in 1..250
                ) throw InvalidMediaEvent()
                val ids = items.toList().map { parseUuid(it.asString("")) }.toSet()
                if (ids.size != items.size()) throw InvalidMediaEvent()
                once(owner, id, type) {
                    val slots = ids.joinToString(",") { "?" }
                    // A replay cannot restore a file that has already been deleted.
                    jdbc.update("""
                        UPDATE media_objects SET expire_at=NULL
                        WHERE owner_id=? AND purpose=? AND status='READY' AND id IN ($slots)
                    """, owner, purpose, *ids.toTypedArray())
                }
            }
            else -> throw InvalidMediaEvent()
        }
    }

    private fun once(owner: UUID, id: UUID, type: String, action: () -> Unit): Boolean =
        tx.execute {
            media.lock(owner)
            val inserted = jdbc.update("""
                INSERT INTO inbox_events(event_id,event_type) VALUES (?,?) ON CONFLICT DO NOTHING
            """, id, type) == 1
            if (inserted) action()
            inserted
        }

    private fun JsonNode.uuid(field: String) = parseUuid(path(field).asString(""))
    private fun parseUuid(text: String): UUID {
        val id = try { UUID.fromString(text) } catch (_: IllegalArgumentException) { throw InvalidMediaEvent() }
        if (!id.toString().equals(text, ignoreCase = true)) throw InvalidMediaEvent()
        return id
    }

    private fun JsonNode.timestamp(field: String): OffsetDateTime = try {
        val text = path(field).asString("")
        if (!timestampFormat.matches(text)) throw InvalidMediaEvent()
        OffsetDateTime.parse(text).also {
            if (it.year !in 1..9999 || (field == "occurred_at" && it.offset.totalSeconds != 0)) throw InvalidMediaEvent()
        }
    } catch (_: java.time.DateTimeException) { throw InvalidMediaEvent() }

    companion object {
        private val timestampFormat = Regex("""\d{4}-\d{2}-\d{2}[Tt]\d{2}:\d{2}:\d{2}(\.\d+)?([Zz]|[+-]\d{2}:\d{2})""")
        const val SUBJECT = "cookie.events.account.deletion.requested.v1"
        const val ATTACHED = "cookie.events.nutrition.media.attached.v1"
        val subjects = listOf(SUBJECT, ATTACHED)
    }
}

@Component
internal class MediaMessaging(
    properties: MediaProperties,
    environment: Environment,
    jdbc: JdbcTemplate,
    inbox: MediaInbox,
    metrics: MeterRegistry,
) {
    private val local = environment.acceptsProfiles(Profiles.of("dev", "test"))
    private val settings = NatsConnectionSettings(properties.natsUrl, local, properties.natsCredentialsPath,
        properties.natsTruststorePath, properties.natsTruststorePassword).also { it.validate() }
    private val connection = NatsConnectionLifecycle(
        options = { settings.options("cookie-media", "_INBOX.cookie.media") },
        initialize = {
            if (local && properties.provisionLocalBroker) {
                DevelopmentJetStreamTopology.ensure(it, STREAM, DURABLE, MediaInbox.subjects)
            }
        },
    )
    private val pending = metrics.gauge("cookie.media.inbox.pending", AtomicLong())
    private fun verifiedConnection(): Connection {
        val active = connection.connection()
        val info = active.jetStreamManagement().getConsumerInfo(STREAM, DURABLE)
        val config = info.consumerConfiguration
        check(config.filterSubjects.orEmpty().toSet() == MediaInbox.subjects.toSet() &&
            config.ackPolicy == AckPolicy.Explicit && config.deliverPolicy == DeliverPolicy.All &&
            config.deliverSubject.isNullOrBlank() && config.maxDeliver == -1L)
        pending.set(info.numPending + info.numAckPending)
        return active
    }

    private val consumer = JetStreamPullConsumer(
        connection = ::verifiedConnection,
        stream = STREAM,
        durable = DURABLE,
        handle = {
            val applied = inbox.receive(it.subject, it.data)
            metrics.counter(if (applied) "cookie.media.inbox.processed" else "cookie.media.inbox.duplicate").increment()
        },
        invalidReason = { if (it is InvalidMediaEvent) "INVALID_MEDIA_EVENT" else null },
        quarantine = { message, reason ->
            jdbc.update("INSERT INTO message_quarantine VALUES (?,?) ON CONFLICT DO NOTHING",
                message.metaData().streamSequence(), reason)
        },
        processed = {}, // Count committed receipts separately from acknowledged duplicates.
        quarantined = { metrics.counter("cookie.media.inbox.quarantined").increment() },
        failed = { metrics.counter("cookie.media.inbox.failures").increment() },
    )

    @Scheduled(fixedDelay = 250)
    fun poll() = consumer.poll()

    fun ready(): Boolean = runCatching { verifiedConnection() }.isSuccess

    @PreDestroy fun close() = connection.close()

    companion object {
        const val STREAM = "COOKIE_EVENTS"
        const val DURABLE = "media-v1"
    }
}
