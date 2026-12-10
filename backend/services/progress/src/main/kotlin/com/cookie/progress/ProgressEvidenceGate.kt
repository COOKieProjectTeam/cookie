package com.cookie.progress

import io.nats.client.JetStreamManagement
import io.nats.client.api.AckPolicy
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
        val interiorDeletions: Long = 0,
    ) {
        companion object {
            fun observe(management: JetStreamManagement, streamName: String, durableName: String): BrokerState {
                val info = management.getStreamInfo(streamName, StreamInfoOptions.allSubjects())
                val stream = info.streamState
                val counts = stream.subjectMap.orEmpty()
                // JetStream reads stream state and subject totals separately. Retry a torn observation
                // before persisting it. Appends after the totals were read do not affect this interval.
                val after = management.getStreamInfo(streamName)
                check(after.createTime == info.createTime && after.streamState.firstSequence == stream.firstSequence &&
                    counts.values.sum() == stream.msgCount) { "Stream changed while sampling retained subjects" }
                val matching = ProgressInbox.subjects.sumOf { counts[it] ?: 0L }
                val durable = management.getConsumerInfo(streamName, durableName)
                val config = durable.consumerConfiguration
                return BrokerState(
                    info.createTime.toInstant(), durable.creationTime.toInstant(),
                    Sample(stream.firstSequence, stream.lastSequence, matching),
                    durable.ackFloor.streamSequence, durable.ackFloor.consumerSequence,
                    durable.numPending + durable.numAckPending,
                    config.filterSubjects.orEmpty().toSet() == ProgressInbox.subjects &&
                        config.ackPolicy == AckPolicy.Explicit && config.deliverPolicy == DeliverPolicy.All,
                    maxOf(stream.deletedCount, after.streamState.deletedCount),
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
        "SELECT NOT reconciliation_required FROM progress_broker_checkpoint WHERE singleton", Boolean::class.java,
    ) == true

    fun requireReadable() {
        if (!ready()) throw ProgressFailure(503, "PROJECTION_RECONCILIATION_REQUIRED")
    }

    fun inspect(observe: () -> BrokerState) {
        intakeValidated = store.transactions.execute {
            // Take the lock before sampling NATS so concurrent replicas cannot pin observations in reverse order.
            store.jdbc.query("SELECT pg_advisory_xact_lock(20261118, 1)", { _, _ -> Unit })
            val state = observe()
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
    }

    private fun verify(state: BrokerState, checkpoint: Checkpoint): Boolean {
        val stream = state.streamCreated.micros().sqlTime()
        val consumer = state.consumerCreated.micros().sqlTime()
        var verified = checkpoint.verified
        var pending: Sample? = null
        var backlogCanExplainGap = true
        // Finish the saved sample first. A busy publisher cannot move its upper bound.
        for (sample in listOfNotNull(checkpoint.sample, state.retained)) {
            if (sample.first - 1 > verified) return block("unobserved_stream_prefix")
            if (sample.last <= verified) continue
            val received = checkNotNull(store.jdbc.queryForObject("""SELECT count(*) FROM progress_broker_receipts
                WHERE stream_created_at=? AND consumer_created_at=? AND stream_sequence BETWEEN ? AND ?""",
                Long::class.java, stream, consumer, sample.first, sample.last))
            val missing = sample.matching - received
            if (missing == 0L) {
                verified = sample.last
            } else {
                // Only retained positions above the ACK floor could still supply a missing receipt.
                val unavailableThrough = maxOf(state.ackFloor, state.retained.first - 1, sample.first - 1)
                val possibleDeliveries = (sample.last - unavailableThrough).coerceAtLeast(0)
                if (missing < 0 || missing > possibleDeliveries) return block("missing_local_receipt")
                backlogCanExplainGap = missing <= state.pending
                pending = sample
                break
            }
        }
        store.jdbc.update("""UPDATE progress_broker_checkpoint SET ack_floor=?,ack_delivery_floor=?,consumer_created_at=?,
            verified_through=?,sample_first=?,sample_last=?,sample_count=? WHERE singleton""",
            state.ackFloor, state.ackDeliveryFloor, consumer, verified, pending?.first, pending?.last, pending?.matching)
        store.jdbc.update("""DELETE FROM progress_broker_receipts WHERE stream_created_at=? AND consumer_created_at=?
            AND stream_sequence < ?""", stream, consumer, minOf(state.retained.first, pending?.first ?: state.retained.first))
        return backlogCanExplainGap && state.retained.first - 1 <= verified
    }

    private fun block(reason: String): Boolean {
        store.jdbc.update("UPDATE progress_broker_checkpoint SET reconciliation_required=true WHERE singleton")
        log.warn("Progress reads need broker reconciliation (reason={})", reason)
        return false
    }

    private fun Instant.micros() = truncatedTo(java.time.temporal.ChronoUnit.MICROS)

    companion object { private val CHECK_TTL_NANOS = Duration.ofMinutes(2).toNanos() }
}
