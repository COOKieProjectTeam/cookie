package com.cookie.progress

import io.nats.client.JetStreamApiException
import io.nats.client.JetStreamManagement
import io.nats.client.api.AckPolicy
import io.nats.client.api.ConsumerConfiguration
import io.nats.client.api.ConsumerInfo
import io.nats.client.api.DeliverPolicy
import io.nats.client.api.StreamInfoOptions
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant

@Component
internal class ProgressEvidenceGate(private val store: ProgressStore) {
    data class Sample(val first: Long, val last: Long, val matching: Long)

    data class BrokerState(
        val streamCreated: Instant, val consumerCreated: Instant, val retained: Sample, val ackFloor: Long,
        val ackDeliveryFloor: Long, val pending: Long, val configurationMatches: Boolean = true,
        val interiorDeletions: Long = 0, val appendedWhileSampling: Long = 0,
    ) {
        companion object {
            fun validConfiguration(config: ConsumerConfiguration) =
                config.filterSubjects.orEmpty().toSet() == ProgressInbox.subjects &&
                    config.ackPolicy == AckPolicy.Explicit && config.deliverPolicy == DeliverPolicy.All &&
                    !config.isHeadersOnly && config.deliverSubject.isNullOrEmpty() && config.maxDeliver == -1L

            fun observe(management: JetStreamManagement, streamName: String, durableName: String): BrokerState {
                val info = management.getStreamInfo(streamName, StreamInfoOptions.allSubjects())
                val stream = info.streamState
                val counts = stream.subjectMap.orEmpty()
                // Bracket the consumer observation too: eviction could reduce pending while the
                // subject counts still include the expired message. Appends can inflate pending.
                val durable = management.getConsumerInfo(streamName, durableName)
                val after = management.getStreamInfo(streamName)
                check(after.createTime == info.createTime && after.streamState.firstSequence == stream.firstSequence &&
                    after.streamState.lastSequence >= stream.lastSequence && counts.values.sum() == stream.msgCount) {
                    "Stream changed while sampling retained subjects"
                }
                val matching = ProgressInbox.subjects.sumOf { counts[it] ?: 0L }
                return BrokerState(
                    info.createTime.toInstant(), durable.creationTime.toInstant(),
                    Sample(stream.firstSequence, stream.lastSequence, matching),
                    durable.ackFloor.streamSequence, durable.ackFloor.consumerSequence,
                    durable.numPending + durable.numAckPending,
                    validConfiguration(durable.consumerConfiguration),
                    maxOf(stream.deletedCount, after.streamState.deletedCount),
                    after.streamState.lastSequence - stream.lastSequence,
                )
            }
        }
    }

    private data class Checkpoint(
        val stream: Instant, val consumer: Instant?, val floor: Long, val deliveryFloor: Long, val blocked: Boolean,
        val verified: Long, val sample: Sample?,
    )

    private val log = LoggerFactory.getLogger(javaClass)
    @Volatile private var intakeValidated = false
    @Volatile private var lastValidatedNanos = 0L

    fun ready(): Boolean = intakeValidated && System.nanoTime() - lastValidatedNanos < CHECK_TTL_NANOS && store.jdbc.queryForObject(
        "SELECT reads_allowed AND NOT reconciliation_required FROM progress_broker_checkpoint WHERE singleton", Boolean::class.java,
    ) == true

    fun requireReadable() {
        if (!ready()) throw ProgressFailure(503, "PROJECTION_RECONCILIATION_REQUIRED")
    }

    // Intake can repair a backlog even while reads are suspended. Only the monitor
    // may create a checkpoint. An epoch change must latch before the first receipt.
    fun acceptsBatch(stream: Instant, consumer: ConsumerInfo): Boolean = store.transactions.execute {
        val matches = store.jdbc.query(
            """SELECT stream_created_at=? AND consumer_created_at=? FROM progress_broker_checkpoint
               WHERE singleton AND consumer_created_at IS NOT NULL AND NOT reconciliation_required FOR UPDATE""",
            { row, _ -> row.getBoolean(1) }, stream.micros().sqlTime(), consumer.creationTime.toInstant().micros().sqlTime(),
        ).singleOrNull() ?: return@execute false
        when {
            !matches -> block("broker_epoch_changed")
            !BrokerState.validConfiguration(consumer.consumerConfiguration) -> block("unexpected_durable_configuration")
            else -> true
        }
    } == true

    fun inspect(observe: () -> BrokerState) {
        var missing: JetStreamApiException? = null
        intakeValidated = store.transactions.execute {
            // Take the lock before sampling NATS so concurrent replicas cannot pin observations in reverse order.
            store.jdbc.query("SELECT pg_advisory_xact_lock(20261118, 1)", { _, _ -> Unit })
            val state = try {
                observe()
            } catch (failure: JetStreamApiException) {
                if (failure.errorCode != 404) throw failure
                store.jdbc.update("UPDATE progress_broker_checkpoint SET reads_allowed=false WHERE singleton")
                missing = failure
                return@execute false
            }
            val stream = state.streamCreated.micros()
            val consumer = state.consumerCreated.micros()
            store.jdbc.update(
                """INSERT INTO progress_broker_checkpoint(stream_created_at,consumer_created_at,ack_floor)
                    VALUES (?,?,0) ON CONFLICT DO NOTHING""", stream.sqlTime(), consumer.sqlTime(),
            )
            val checkpoint = store.jdbc.queryForObject(
                "SELECT * FROM progress_broker_checkpoint WHERE singleton FOR UPDATE",
                { row, _ -> Checkpoint(checkNotNull(row.instant("stream_created_at")), row.instant("consumer_created_at"),
                    row.getLong("ack_floor"), row.getLong("ack_delivery_floor"), row.getBoolean("reconciliation_required"),
                    row.getLong("verified_through"), row.getObject("sample_first", Long::class.javaObjectType)?.let {
                        Sample(it, row.getLong("sample_last"), row.getLong("sample_count"))
                    }) },
            )
            when {
                checkpoint.blocked -> false
                checkpoint.stream != stream || checkpoint.consumer?.let { it != consumer } == true -> block("broker_epoch_changed")
                !state.configurationMatches -> block("unexpected_durable_configuration")
                state.ackFloor < checkpoint.floor || state.ackDeliveryFloor < checkpoint.deliveryFloor -> block("ack_floor_rewound")
                state.retained.last < maxOf(checkpoint.verified, checkpoint.sample?.last ?: 0L) -> block("stream_rewound")
                state.interiorDeletions > 0 -> block("stream_interior_deletion")
                else -> verify(state, checkpoint)
            }
        } == true
        if (intakeValidated) lastValidatedNanos = System.nanoTime()
        missing?.let { throw IllegalStateException("Progress broker topology unavailable", it) }
    }

    private fun verify(state: BrokerState, checkpoint: Checkpoint): Boolean {
        val stream = state.streamCreated.micros().sqlTime()
        val consumer = state.consumerCreated.micros().sqlTime()
        val live = state.retained
        val saved = checkpoint.sample ?: live
        if (saved.first - 1 > checkpoint.verified || live.first - 1 > saved.last) return block("unobserved_stream_prefix")

        // Check the saved interval and all retained positions (including the verified prefix) in
        // one PostgreSQL snapshot. Concurrent commits must count in both overlapping intervals.
        val unavailable = maxOf(checkpoint.verified, state.ackFloor, live.first - 1)
        val receipts = store.jdbc.queryForObject(
            """SELECT count(*) FILTER (WHERE stream_sequence BETWEEN ? AND ?),
                      count(*) FILTER (WHERE stream_sequence >= ?),
                      count(*) FILTER (WHERE stream_sequence > ? AND stream_sequence <= ?),
                      count(*) FILTER (WHERE stream_sequence > ?),
                      count(*) FILTER (WHERE stream_sequence BETWEEN ? AND ?)
               FROM progress_broker_receipts WHERE stream_created_at=? AND consumer_created_at=?
                 AND stream_sequence BETWEEN ? AND ?""",
            { row, _ -> Receipts(row.getLong(1), row.getLong(2), row.getLong(3), row.getLong(4), row.getLong(5)) },
            saved.first, saved.last, live.first, unavailable, saved.last, unavailable, live.first, state.ackFloor,
            stream, consumer, minOf(saved.first, live.first), live.last,
        )
        val savedMissing = saved.matching - receipts.saved
        val liveMissing = live.matching - receipts.live
        // A missing position must still be retained, unacknowledged, and have no receipt yet.
        // Newer deliveries cannot repair an expired hole or replace an earlier committed effect.
        if (savedMissing !in 0..liveMissing || liveMissing > state.pending ||
            savedMissing > (saved.last - unavailable).coerceAtLeast(0) - receipts.savedAbove ||
            liveMissing > (live.last - unavailable).coerceAtLeast(0) - receipts.liveAbove
        ) return block("missing_local_receipt")

        val (verified, pending) = when {
            savedMissing > 0 -> checkpoint.verified to saved
            liveMissing > 0 -> saved.last to live
            else -> live.last to null
        }
        // Pending includes committed deliveries awaiting ACK and possibly newer publications.
        // Wait for another observation when their positions are ambiguous, without latching.
        val readable = live.first - 1 <= verified && (liveMissing == 0L ||
            live.matching - receipts.acknowledged <= state.pending - state.appendedWhileSampling)
        store.jdbc.update("""UPDATE progress_broker_checkpoint SET ack_floor=?,ack_delivery_floor=?,consumer_created_at=?,
            verified_through=?,sample_first=?,sample_last=?,sample_count=?,reads_allowed=? WHERE singleton""",
            state.ackFloor, state.ackDeliveryFloor, consumer, verified, pending?.first, pending?.last, pending?.matching, readable)
        store.jdbc.update("""DELETE FROM progress_broker_receipts WHERE stream_created_at=? AND consumer_created_at=?
            AND stream_sequence < ?""", stream, consumer, minOf(state.retained.first, pending?.first ?: state.retained.first))
        return readable
    }

    private data class Receipts(
        val saved: Long, val live: Long, val savedAbove: Long, val liveAbove: Long, val acknowledged: Long,
    )

    private fun block(reason: String): Boolean {
        store.jdbc.update("UPDATE progress_broker_checkpoint SET reconciliation_required=true,reads_allowed=false WHERE singleton")
        log.warn("Progress reads need broker reconciliation (reason={})", reason)
        return false
    }

    private fun Instant.micros() = truncatedTo(java.time.temporal.ChronoUnit.MICROS)

    companion object { private val CHECK_TTL_NANOS = Duration.ofMinutes(2).toNanos() }
}
