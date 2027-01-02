package com.cookie.web_bff.messaging

import com.cookie.web_bff.session.StoreBinding
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper
import java.security.MessageDigest
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

internal class InvalidSiteDeletion : RuntimeException()

/** This is the site-only consumer. The status capability survives independently of the session. */
internal class SiteDeletion(
    source: DataSource,
    binding: StoreBinding,
    private val mapper: ObjectMapper,
) {
    private val db = JdbcTemplate(source)
    private val tx = TransactionTemplate(JdbcTransactionManager(source))

    init {
        binding.requireReady(db)
        check(db.queryForObject("SELECT current_database() = 'web_bff_site'", Boolean::class.java) == true)
    }

    private data class Request(val event: UUID, val account: UUID, val deletion: UUID, val requested: Instant)

    private fun parse(subject: String, data: ByteArray): Request = try {
        require(subject == SUBJECT && data.size <= 65_536)
        val event = mapper.readTree(data)
        require(event.path("event_type").asString() == "account.deletion.requested")
        require(event.path("event_version").isIntegralNumber && event.path("event_version").asString() == "1")
        require(event.path("producer").asString() == "identity" && event.path("aggregate_type").asString() == "account")
        val payload = event.path("payload")
        fun uuid(value: String) = UUID.fromString(value).also { require(it.toString().equals(value, true)) }
        val account = uuid(payload.path("accountId").asString())
        require(account == uuid(event.path("aggregate_id").asString()))
        Instant.parse(event.path("occurred_at").asString())
        val requested = payload.path("requestedAt").asString()
        require(requested.length in 20..35 && requested[4] == '-' && requested.take(4).toInt() in 1..9999)
        Request(uuid(event.path("event_id").asString()), account,
            uuid(payload.path("deletionRequestId").asString()), Instant.parse(requested))
    } catch (_: Exception) {
        throw InvalidSiteDeletion()
    }

    fun handle(subject: String, data: ByteArray): Boolean {
        val request = parse(subject, data)
        return checkNotNull(tx.execute {
            db.queryForList(
                "SELECT pg_advisory_xact_lock(hashtextextended('web_bff:account:' || ?::text, 0))",
                request.account,
            )
            val inserted = db.update(
                "INSERT INTO web_bff.inbox_events(event_id) VALUES (?) ON CONFLICT DO NOTHING",
                request.event,
            )
            if (inserted == 1) {
                db.update(
                    """INSERT INTO web_bff.account_tombstones(account_id, deletion_request_id, deleted_at)
                       VALUES (?, ?, ?) ON CONFLICT DO NOTHING""",
                    request.account, request.deletion, Timestamp.from(request.requested),
                )
            }
            if (db.queryForObject(
                    """SELECT EXISTS(SELECT FROM web_bff.account_tombstones
                       WHERE account_id = ? AND deletion_request_id = ?)""",
                    Boolean::class.java, request.account, request.deletion,
                ) != true
            ) throw InvalidSiteDeletion()
            if (inserted == 0) return@execute false

            // FK cascades remove linked login attempts and pending email changes.
            db.update("DELETE FROM web_bff.sessions WHERE account_id = ?", request.account)
            db.update(
                """UPDATE web_bff.deletion_receipts SET account_id = NULL, retry_key_cipher = NULL
                   WHERE account_id = ?""",
                request.account,
            )
            true
        })
    }

    fun quarantine(sequence: Long, data: ByteArray) {
        db.update(
            """INSERT INTO web_bff.message_quarantine(stream_sequence, message_hash, reason)
               VALUES (?, ?, 'invalid_deletion_envelope') ON CONFLICT DO NOTHING""",
            sequence, MessageDigest.getInstance("SHA-256").digest(data),
        )
    }

    companion object {
        const val SUBJECT = "cookie.events.account.deletion.requested.v1"
        const val STREAM = "COOKIE_EVENTS"
        const val DURABLE = "web-bff-site-deletion-v1"
    }
}
