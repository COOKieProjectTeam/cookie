package com.cookie.identity.persistence

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import java.time.Duration
import java.time.Instant
import java.util.UUID

@Repository
class JdbcOutboxRepository(
    private val jdbc: JdbcTemplate,
) {
    fun insert(
        eventId: UUID,
        eventType: String,
        eventVersion: Int,
        aggregateType: String,
        aggregateId: String,
        payloadJson: String,
        occurredAt: Instant,
        correlationId: UUID?,
        causationId: UUID?,
        traceId: String?,
    ) {
        requireActiveTransaction("Insert transactional outbox event")
        requireSingleRow(
            "Insert outbox event",
            jdbc.update(
                """
                INSERT INTO outbox_events(
                    event_id, event_type, event_version, aggregate_type, aggregate_id,
                    payload, occurred_at, available_at, correlation_id,
                    causation_id, trace_id
                ) VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?)
                """.trimIndent(),
                eventId,
                eventType,
                eventVersion,
                aggregateType,
                aggregateId,
                payloadJson,
                occurredAt.asJdbcTimestamp(),
                occurredAt.asJdbcTimestamp(),
                correlationId,
                causationId,
                traceId,
            ),
        )
    }

    fun rememberEmailOwner(eventId: UUID, accountId: UUID) {
        requireActiveTransaction("Associate email with owner for erasure")
        requireSingleRow(
            "Associate email with owner for erasure",
            jdbc.update(
                "INSERT INTO identity_email_dispatches(event_id, account_id) VALUES (?, ?)",
                eventId, accountId,
            ),
        )
    }

    fun claim(batchSize: Int, lease: Duration, claimId: UUID): List<OutboxRecord> {
        require(batchSize > 0) { "Outbox batch size must be positive" }
        require(!lease.isZero && !lease.isNegative) { "Outbox lease must be positive" }
        val leaseMillis = lease.toMillis().also { require(it > 0) { "Outbox lease is too small" } }

        return jdbc.query(
            """
            WITH candidates AS (
                SELECT event_id
                FROM outbox_events
                WHERE published_at IS NULL
                  AND available_at <= statement_timestamp()
                  AND (claimed_until IS NULL OR claimed_until <= statement_timestamp())
                ORDER BY COALESCE(replay_queued_at, occurred_at), event_id
                FOR UPDATE SKIP LOCKED
                LIMIT ?
            )
            UPDATE outbox_events o
            SET claim_id = ?,
                claimed_until = statement_timestamp() + (? * interval '1 millisecond'),
                attempt_count = attempt_count + 1
            FROM candidates c
            WHERE o.event_id = c.event_id
            RETURNING o.event_id, o.claim_id, o.event_type, o.event_version,
                      o.aggregate_type, o.aggregate_id, o.payload::text,
                      o.occurred_at, o.attempt_count, o.correlation_id,
                      o.causation_id, o.trace_id
            """.trimIndent(),
            { result, _ ->
                OutboxRecord(
                    eventId = result.getObject("event_id", UUID::class.java),
                    claimId = result.getObject("claim_id", UUID::class.java),
                    eventType = result.getString("event_type"),
                    eventVersion = result.getInt("event_version"),
                    aggregateType = result.getString("aggregate_type"),
                    aggregateId = result.getString("aggregate_id"),
                    payload = result.getString("payload"),
                    occurredAt = result.getTimestamp("occurred_at").toInstant(),
                    attemptCount = result.getInt("attempt_count"),
                    correlationId = result.getObject("correlation_id", UUID::class.java),
                    causationId = result.getObject("causation_id", UUID::class.java),
                    traceId = result.getString("trace_id"),
                )
            },
            batchSize,
            claimId,
            leaseMillis,
        )
    }

    fun markPublished(eventId: UUID, claimId: UUID): Boolean = jdbc.update(
        """
        UPDATE outbox_events
        SET published_at = GREATEST(statement_timestamp(), occurred_at),
            claim_id = NULL, claimed_until = NULL, last_error = NULL
        WHERE event_id = ? AND claim_id = ? AND published_at IS NULL
        """.trimIndent(),
        eventId,
        claimId,
    ) == 1

    fun release(eventId: UUID, claimId: UUID, delay: Duration, error: String): Instant? {
        require(!delay.isNegative) { "Outbox retry delay must not be negative" }
        val delayMillis = delay.toMillis()
        return jdbc.query(
            """
            UPDATE outbox_events
            SET available_at = statement_timestamp() + (? * interval '1 millisecond'),
                claim_id = NULL, claimed_until = NULL, last_error = ?
            WHERE event_id = ? AND claim_id = ? AND published_at IS NULL
            RETURNING available_at
            """.trimIndent(),
            { result, _ -> result.getTimestamp("available_at").toInstant() },
            delayMillis,
            error.take(MAX_ERROR_LENGTH),
            eventId,
            claimId,
        ).singleOrNull()
    }

    fun deletePublishedBefore(olderThan: Instant, batchSize: Int): Int {
        require(batchSize > 0) { "Outbox cleanup batch size must be positive" }
        return jdbc.update(
            """
            WITH expired AS (
                SELECT event_id
                FROM outbox_events
                WHERE published_at IS NOT NULL AND (
                    published_at < ? OR (replay_queued_at IS NOT NULL AND occurred_at < ?)
                )
                ORDER BY published_at, event_id
                FOR UPDATE SKIP LOCKED
                LIMIT ?
            )
            DELETE FROM outbox_events o
            USING expired e
            WHERE o.event_id = e.event_id
            """.trimIndent(),
            olderThan.asJdbcTimestamp(),
            olderThan.asJdbcTimestamp(),
            batchSize,
        )
    }

    fun backlogSnapshot(): OutboxBacklogSnapshot = requireNotNull(
        jdbc.query(
            """
            SELECT count(*)::bigint AS pending_count,
                   COALESCE(
                       GREATEST(0, EXTRACT(EPOCH FROM (statement_timestamp() - min(COALESCE(replay_queued_at, occurred_at))))),
                       0
                   )::double precision AS oldest_pending_age_seconds
            FROM outbox_events
            WHERE published_at IS NULL
            """.trimIndent(),
            { result, _ ->
                OutboxBacklogSnapshot(
                    pendingCount = result.getLong("pending_count"),
                    oldestPendingAgeSeconds = result.getDouble("oldest_pending_age_seconds"),
                )
            },
        ).singleOrNull(),
    )

    fun rememberDeletionEvent(requestId: UUID, eventId: UUID) {
        requireActiveTransaction("Record deletion event identity")
        requireSingleRow(
            "Record deletion event identity",
            jdbc.update(
                "UPDATE account_deletion_requests SET replay_event_id=? WHERE id=? AND replay_event_id IS NULL",
                eventId, requestId,
            ),
        )
    }

    /**
     * Advance the durable cursor and enqueue in one statement. The first pass preserves
     * a legacy outbox UUID when it still exists. If retention already removed it,
     * persist a recovery UUID once. Never reset a pending publication, lease or backoff.
     */
    fun reconcilePendingDeletions(): Int {
        requireActiveTransaction("Reconcile pending account deletions")
        // Only one replica may allocate the remaining replay capacity. The next
        // statement gets a fresh READ COMMITTED snapshot after acquiring the lock.
        if (jdbc.queryForObject(
                "SELECT pg_try_advisory_xact_lock(hashtextextended('identity:deletion-replay', 0))",
                Boolean::class.java,
            ) != true
        ) return 0
        return enqueueDeletionReplays()
    }

    private fun enqueueDeletionReplays(): Int = jdbc.update(
        """
        WITH due AS MATERIALIZED (
            SELECT d.id, COALESCE(d.replay_event_id, (
                SELECT o.event_id FROM outbox_events o
                WHERE o.event_type = 'account.deletion.requested' AND o.event_version = 1
                  AND o.aggregate_id = d.account_id::text AND o.payload->>'deletionRequestId' = d.id::text
                ORDER BY o.occurred_at, o.event_id LIMIT 1
            ), uuidv7()) AS event_id
            FROM account_deletion_requests d
            WHERE d.status = 'DELETION_PENDING'
              AND COALESCE(d.last_reconciled_at, d.requested_at) <= statement_timestamp() - interval '24 hours'
            ORDER BY COALESCE(d.last_reconciled_at, d.requested_at), d.id
            LIMIT (SELECT LEAST(20, GREATEST(0, 100 - count(*))) FROM outbox_events
                   WHERE published_at IS NULL AND replay_queued_at IS NOT NULL)
            FOR UPDATE OF d SKIP LOCKED
        ), checked AS (
            UPDATE account_deletion_requests d
            SET last_reconciled_at = statement_timestamp(), replay_event_id = due.event_id
            FROM due WHERE d.id = due.id
            RETURNING d.id, d.account_id, d.requested_at, d.replay_event_id
        )
        INSERT INTO outbox_events AS o (
            event_id, event_type, event_version, aggregate_type, aggregate_id,
            payload, occurred_at, available_at, replay_queued_at
        )
        SELECT replay_event_id, 'account.deletion.requested', 1, 'account', account_id::text,
               jsonb_build_object('accountId', account_id, 'deletionRequestId', id,
                   'requestedAt', to_char(requested_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')),
               requested_at, statement_timestamp(), statement_timestamp()
        FROM checked
        ON CONFLICT (event_id) DO UPDATE
        SET published_at = NULL, available_at = EXCLUDED.available_at,
            correlation_id = NULL, causation_id = NULL, trace_id = NULL,
            replay_queued_at = EXCLUDED.replay_queued_at, attempt_count = 0, last_error = NULL
        WHERE o.published_at IS NOT NULL AND o.event_type = EXCLUDED.event_type
          AND o.event_version = EXCLUDED.event_version AND o.aggregate_id = EXCLUDED.aggregate_id
          AND o.payload->>'deletionRequestId' = EXCLUDED.payload->>'deletionRequestId'
        """.trimIndent(),
    )

    private companion object {
        const val MAX_ERROR_LENGTH = 1000
    }
}
