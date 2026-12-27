package com.cookie.meal_planner.messaging

import io.nats.client.JetStreamManagement
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import tools.jackson.databind.json.JsonMapper

/** Only a dev/test topology owner may query stream metadata directly. Production consumes a
 * bounded, read-only observation from the operations network and keeps its pull-only ACL. */
internal data class RetentionReport(
    val sampled: Instant, val stream: Instant, val durable: Instant,
    val first: Long, val last: Long, val drained: Boolean, val consistent: Boolean,
) {
    companion object {
        private val json = JsonMapper.builder().build()

        fun inspect(manager: JetStreamManagement): RetentionReport {
            val sampled = Instant.now()
            val before = manager.getStreamInfo(MealPlannerBroker.STREAM)
            val consumer = manager.getConsumerInfo(MealPlannerBroker.STREAM,MealPlannerDeletion.CONSUMER)
            val after = manager.getStreamInfo(MealPlannerBroker.STREAM)
            return RetentionReport(sampled,before.createTime.toInstant(),consumer.creationTime.toInstant(),
                after.streamState.firstSequence,before.streamState.lastSequence,
                consumer.numPending==0L && consumer.numAckPending==0L,
                before.createTime==after.createTime &&
                    before.streamState.deletedCount==0L && after.streamState.deletedCount==0L)
        }

        fun read(path: String): RetentionReport {
            val bytes = Files.newInputStream(Path.of(path)).use { it.readNBytes(4097) }
            require(bytes.size<=4096)
            val node = json.readTree(bytes)
            fun timestamp(field: String) = Instant.parse(node.path(field).asString())
            fun number(field: String) = node.path(field).let {
                require(it.isIntegralNumber && it.canConvertToLong() && it.asLong()>=0)
                it.asLong()
            }
            require(node.path("drained").isBoolean && node.path("consistent").isBoolean)
            return RetentionReport(timestamp("sampled"),timestamp("stream"),timestamp("durable"),
                number("first"),number("last"),node.path("drained").asBoolean(),node.path("consistent").asBoolean())
        }
    }
}
