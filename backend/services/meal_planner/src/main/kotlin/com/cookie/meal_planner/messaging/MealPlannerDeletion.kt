package com.cookie.meal_planner.messaging

import com.cookie.meal_planner.persistence.MealPlannerDatabase
import com.cookie.platform.messaging.JetStreamPullConsumer
import com.cookie.meal_planner.config.MealPlannerProperties
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import java.util.UUID

class InvalidMealPlannerEvent(val reason: String) : RuntimeException(reason)

@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = ["cookie.meal-planner.mode"], havingValue = "api", matchIfMissing = true)
class MealPlannerDeletion(private val database: MealPlannerDatabase, private val mapper: ObjectMapper) {
    private data class Request(val event: UUID, val account: UUID, val deletion: UUID, val requestedAt: Instant)

    fun handle(subject: String, body: ByteArray): Boolean {
        val request = try {
            require(subject == SUBJECT && body.size <= 65536)
            val event = mapper.readTree(body)
            require(event.path("event_version").isIntegralNumber && event.path("event_version").asString() == "1")
            require(event.path("event_type").asString() == TYPE && event.path("producer").asString() == "identity")
            require(event.path("aggregate_type").asString() == "account")
            timestamp(event.path("occurred_at").asString())
            val payload = event.path("payload")
            val account = uuid(payload.path("accountId").asString())
            require(uuid(event.path("aggregate_id").asString()) == account)
            Request(uuid(event.path("event_id").asString()), account,
                uuid(payload.path("deletionRequestId").asString()),
                timestamp(payload.path("requestedAt").asString()))
        } catch (_: Exception) {
            throw InvalidMealPlannerEvent("invalid_deletion_envelope")
        }
        return database.transact {
            database.lock(request.account)
            val inserted = database.jdbc.update(
                "INSERT INTO inbox_events(consumer_name,event_id,event_type) VALUES (?,?,?) ON CONFLICT DO NOTHING",
                CONSUMER, request.event, TYPE,
            )
            if (inserted == 0) return@transact false
            database.jdbc.update(
                "INSERT INTO account_tombstones(account_id,deletion_request_id,deleted_at) VALUES (?,?,?) ON CONFLICT DO NOTHING",
                request.account, request.deletion, java.sql.Timestamp.from(request.requestedAt),
            )
            database.jdbc.update("DELETE FROM planner_accounts WHERE account_id=?", request.account)
            check(database.jdbc.queryForObject("SELECT public.meal_planner_erased(?)",Boolean::class.java,request.account)==true)
            true
        }
    }

    // The full Java Instant range cannot be represented by PostgreSQL timestamptz.
    private fun timestamp(value: String): Instant {
        require(value.length in 20..35 && value[4] == '-' && value.take(4).toInt() in 1..9999)
        return Instant.parse(value)
    }

    private fun uuid(value: String): UUID = UUID.fromString(value).also {
        require(it.toString().equals(value, ignoreCase = true))
    }

    companion object {
        const val CONSUMER = "meal-planner-lifecycle-v1"
        const val TYPE = "account.deletion.requested"
        const val SUBJECT = "cookie.events.account.deletion.requested.v1"
    }
}

@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = ["cookie.meal-planner.mode"], havingValue = "api", matchIfMissing = true)
class MealPlannerConsumer(
    private val broker: MealPlannerBroker,
    private val properties: MealPlannerProperties,
    deletion: MealPlannerDeletion,
    profiles: PlannerCalendarUpdates, facts: AssignmentFacts,
    private val database: MealPlannerDatabase,
    private val metrics: MeterRegistry,
) {
    private val failures = metrics.counter("cookie.meal_planner.inbox.failures")
    private val quarantined = metrics.counter("cookie.meal_planner.inbox.quarantined")
    private val duplicates = metrics.counter("cookie.meal_planner.inbox.duplicates")
    private val guardFailures = metrics.counter("cookie.meal_planner.consumer.observation.failures")
    private val calendarPending = metrics.gauge("cookie.meal_planner.calendar.pending", java.util.concurrent.atomic.AtomicLong(-1))
    private val pending = metrics.gauge("cookie.meal_planner.consumer.pending", java.util.concurrent.atomic.AtomicLong(-1))
    private val acks = metrics.gauge("cookie.meal_planner.consumer.ack.pending", java.util.concurrent.atomic.AtomicLong(-1))
    private val redeliveries = metrics.gauge("cookie.meal_planner.consumer.redeliveries", java.util.concurrent.atomic.AtomicLong(-1))
    private val success = java.util.concurrent.atomic.AtomicLong()
    init {
        if (!broker.local) require(properties.retentionReport.isNotBlank()) {
            "Production MealPlanner requires a read-only JetStream retention report"
        }
        io.micrometer.core.instrument.Gauge.builder("cookie.meal_planner.consumer.last.success.age",success) { last ->
            val start = last.get()
            if (start==0L) -1.0 else (System.nanoTime()-start)/1_000_000_000.0
        }.baseUnit("seconds").register(metrics)
    }
    // A profile backlog must not affect evidence that account deletions have drained.
    private val runner = consumer(MealPlannerDeletion.CONSUMER, MealPlannerDeletion.SUBJECT) {
        deletion.handle(MealPlannerDeletion.SUBJECT,it)
    }
    private val calendar = consumer(PlannerCalendarUpdates.CONSUMER, PlannerCalendarUpdates.SUBJECT, profiles::handle)

    private val assignments=AssignmentFacts.Source.entries.associateWith { source ->
        consumer(source.durable,source.subject) { facts.handle(source,it) }
    }

    @Scheduled(fixedDelay = 100)
    fun pollCooking() {
        if (properties.messagingEnabled) assignments.getValue(AssignmentFacts.Source.RECIPE).poll()
    }

    @Scheduled(fixedDelay = 100)
    fun pollDiary() {
        if (properties.messagingEnabled) assignments.getValue(AssignmentFacts.Source.NUTRITION).poll()
    }

    private fun consumer(durable: String, subject: String, process: (ByteArray) -> Boolean) = JetStreamPullConsumer(
        connection = broker::connection,
        stream = MealPlannerBroker.STREAM,
        durable = durable,
        handle = {
            if (it.subject != subject) throw InvalidMealPlannerEvent("unexpected_subject")
            if (!process(it.data)) duplicates.increment()
        },
        invalidReason = { (it as? InvalidMealPlannerEvent)?.reason },
        quarantine = { message, reason ->
            val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(message.data))
            database.transact {
                // Skipping an invalid deletion must also close personal reads and writes.
                if (durable == MealPlannerDeletion.CONSUMER)
                    database.jdbc.execute("SELECT public.observe_meal_planner_delivery(NULL,0,0,clock_timestamp(),false)")
                database.jdbc.update(
                    "INSERT INTO message_quarantine(message_hash,subject,reason,stream_sequence) VALUES (?,?,?,?) ON CONFLICT DO NOTHING",
                    digest, message.subject.take(255), reason, message.metaData().streamSequence(),
                )
            }
        },
        processed = {
            if (durable == MealPlannerDeletion.CONSUMER) success.set(System.nanoTime())
            metrics.counter("cookie.meal_planner.inbox.processed").increment()
        },
        quarantined = { quarantined.increment() },
        failed = { failures.increment() },
        recoveryFailed = { metrics.counter("cookie.meal_planner.inbox.recovery.failures").increment() },
    )

    private fun io.nats.client.api.ConsumerConfiguration.matches(subject: String) =
        filterSubjects==listOf(subject) && ackPolicy==io.nats.client.api.AckPolicy.Explicit &&
            deliverPolicy==io.nats.client.api.DeliverPolicy.All && ackWait==java.time.Duration.ofSeconds(60) &&
            maxDeliver == -1L && maxAckPending==100L

    private fun observe(report: RetentionReport?) {
        database.jdbc.queryForObject("SELECT public.observe_meal_planner_delivery(?,?,?,?,?)",Boolean::class.java,
            report?.let { "${it.stream}/${it.durable}" },report?.first ?: 0L,report?.last ?: 0L,
            java.sql.Timestamp.from(report?.sampled ?: Instant.now()),report?.drained ?: false)
    }

    @Scheduled(fixedDelay = 30_000)
    fun sampleBacklog() {
        if (!properties.messagingEnabled) return
        val sample = runCatching {
            broker.connection().jetStreamManagement().getConsumerInfo(MealPlannerBroker.STREAM,MealPlannerDeletion.CONSUMER)
        }
        val info = sample.getOrNull()
        val missing = (sample.exceptionOrNull() as? io.nats.client.JetStreamApiException)?.errorCode == 404
        // A transient timeout leaves the last observation intact. It expires even across restarts.
        if (missing) observe(null)
        if (info!=null) {
            val valid = info.consumerConfiguration.matches(MealPlannerDeletion.SUBJECT)
            if (!valid) observe(null)
            else runCatching {
                val report = if (broker.local && properties.provisionLocalBroker)
                    RetentionReport.inspect(broker.connection().jetStreamManagement())
                else RetentionReport.read(properties.retentionReport)
                observe(report.takeIf { it.durable==info.creationTime.toInstant() && it.consistent })
            }.onFailure { guardFailures.increment() }
        }
        pending.set(info?.numPending ?: -1L)
        acks.set(info?.numAckPending ?: -1L)
        redeliveries.set(info?.redelivered ?: -1L)
    }

    @Scheduled(fixedDelay = 30_000)
    fun sampleCalendarBacklog() {
        if (!properties.messagingEnabled) return
        val backlog = runCatching {
            val info = broker.connection().jetStreamManagement()
                .getConsumerInfo(MealPlannerBroker.STREAM,PlannerCalendarUpdates.CONSUMER)
            require(info.consumerConfiguration.matches(PlannerCalendarUpdates.SUBJECT))
            info.numPending + info.numAckPending
        }.getOrElse {
            metrics.counter("cookie.meal_planner.calendar.observation.failures").increment()
            -1L
        }
        calendarPending.set(backlog)
    }

    @Scheduled(fixedDelay = 100)
    fun pollCalendar() {
        if (properties.messagingEnabled) calendar.poll()
    }

    @Scheduled(fixedDelay = 100)
    fun poll() {
        if (properties.messagingEnabled) runner.poll()
    }
}
