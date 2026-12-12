package com.cookie.recipe.messaging

import com.cookie.recipe.persistence.RecipeDatabase
import com.cookie.platform.messaging.JetStreamPullConsumer
import com.cookie.recipe.config.RecipeProperties
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import java.util.UUID

class InvalidRecipeEvent(val reason: String) : RuntimeException(reason)

@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = ["cookie.recipe.mode"], havingValue = "api", matchIfMissing = true)
class RecipeDeletion(private val database: RecipeDatabase, private val mapper: ObjectMapper) {
    private data class Request(val event: UUID, val account: UUID, val deletion: UUID, val requestedAt: Instant)

    fun handle(subject: String, body: ByteArray) {
        val request = try {
            require(subject == SUBJECT && body.size <= 65536)
            val event = mapper.readTree(body)
            require(event.path("event_version").isIntegralNumber && event.path("event_version").asString() == "1")
            require(event.path("event_type").asString() == TYPE && event.path("producer").asString() == "identity")
            require(event.path("aggregate_type").asString() == "account")
            Instant.parse(event.path("occurred_at").asString())
            val payload = event.path("payload")
            val account = uuid(payload.path("accountId").asString())
            require(uuid(event.path("aggregate_id").asString()) == account)
            Request(uuid(event.path("event_id").asString()), account,
                uuid(payload.path("deletionRequestId").asString()),
                Instant.parse(payload.path("requestedAt").asString()))
        } catch (_: Exception) {
            throw InvalidRecipeEvent("invalid_deletion_envelope")
        }
        database.transactions.executeWithoutResult {
            database.lock(request.account)
            val inserted = database.jdbc.update(
                "INSERT INTO inbox_events(consumer_name,event_id,event_type) VALUES (?,?,?) ON CONFLICT DO NOTHING",
                CONSUMER, request.event, TYPE,
            )
            if (inserted == 0) return@executeWithoutResult
            database.jdbc.update(
                "INSERT INTO account_tombstones(account_id,deletion_request_id,deleted_at) VALUES (?,?,?) ON CONFLICT DO NOTHING",
                request.account, request.deletion, java.sql.Timestamp.from(request.requestedAt),
            )
            database.jdbc.update("DELETE FROM recipe_account_state WHERE account_id=?", request.account)
        }
    }

    private fun uuid(value: String): UUID = UUID.fromString(value).also {
        require(it.toString().equals(value, ignoreCase = true))
    }

    companion object {
        const val CONSUMER = "recipe-lifecycle-v1"
        const val TYPE = "account.deletion.requested"
        const val SUBJECT = "cookie.events.account.deletion.requested.v1"
    }
}

@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = ["cookie.recipe.mode"], havingValue = "api", matchIfMissing = true)
class RecipeConsumer(
    broker: RecipeBroker,
    private val properties: RecipeProperties,
    deletion: RecipeDeletion,
    database: RecipeDatabase,
    metrics: MeterRegistry,
) {
    private val failures = metrics.counter("cookie.recipe.inbox.failures")
    private val quarantined = metrics.counter("cookie.recipe.inbox.quarantined")
    private val runner = JetStreamPullConsumer(
        connection = broker::connection,
        stream = RecipeBroker.STREAM,
        durable = RecipeDeletion.CONSUMER,
        handle = { deletion.handle(it.subject, it.data) },
        invalidReason = { (it as? InvalidRecipeEvent)?.reason },
        quarantine = { message, reason ->
            val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(message.data))
            database.transactions.executeWithoutResult {
                database.jdbc.update(
                    "INSERT INTO message_quarantine(message_hash,subject,reason,stream_sequence) VALUES (?,?,?,?) ON CONFLICT DO NOTHING",
                    digest, message.subject.take(255), reason, message.metaData().streamSequence(),
                )
            }
        },
        processed = { metrics.counter("cookie.recipe.inbox.processed").increment() },
        quarantined = { quarantined.increment() },
        failed = { failures.increment() },
    )

    @Scheduled(fixedDelay = 100)
    fun poll() {
        if (properties.messagingEnabled) runner.poll()
    }
}
