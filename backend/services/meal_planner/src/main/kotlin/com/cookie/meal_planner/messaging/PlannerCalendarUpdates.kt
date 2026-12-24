package com.cookie.meal_planner.messaging

import com.cookie.meal_planner.persistence.MealPlannerDatabase
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** A profile event can advance a local check. Only the verified User calendar can change the zone. */
@Component
@ConditionalOnProperty(name = ["cookie.meal-planner.mode"], havingValue = "api", matchIfMissing = true)
class PlannerCalendarUpdates(
    private val db: MealPlannerDatabase, private val mapper: ObjectMapper, private val clock: Clock,
) {
    private data class Signal(val event: UUID, val account: UUID, val version: Long, val relevant: Boolean)

    private fun parse(body: ByteArray): Signal = try {
        require(body.size <= 65536)
        val event = mapper.readTree(body)
        fun uuid(value: String) = UUID.fromString(value).also { require(it.toString().equals(value,true)) }
        require(event.path("event_type").asString() == TYPE && event.path("producer").asString() == "user")
        require(event.path("event_version").isIntegralNumber && event.path("event_version").asString() == "1")
        require(event.path("aggregate_type").asString() == "user" && event.path("aggregate_version").isIntegralNumber)
        val version = event.path("aggregate_version").asString().toLong()
        require(version > 0)
        Instant.parse(event.path("occurred_at").asString())
        val payload = event.path("payload")
        val account = uuid(payload.path("userId").asString())
        require(account == uuid(event.path("aggregate_id").asString()))
        val fields = payload.path("changedFields")
        require(fields.isArray && fields.values().all { it.isString })
        Signal(uuid(event.path("event_id").asString()),account,version,
            fields.values().any { it.asString() in CALENDAR_FIELDS })
    } catch (_: Exception) {
        throw InvalidMealPlannerEvent("invalid_profile_envelope")
    }

    fun handle(body: ByteArray): Boolean {
        val signal = parse(body)
        return db.transact {
            db.lock(signal.account)
            val deleted = db.deleted(signal.account)
            val inserted = db.jdbc.update(
                "INSERT INTO inbox_events(consumer_name,event_id,event_type) VALUES (?,?,?) ON CONFLICT DO NOTHING",
                CONSUMER, signal.event, TYPE,
            )
            if (inserted == 0) return@transact false
            if (signal.relevant && !deleted) {
                val now = Timestamp.from(clock.instant())
                db.jdbc.update("""UPDATE subscription_periods SET calendar_signal=?,check_after=least(check_after,?)
                    WHERE account_id=? AND status='ACTIVE' AND calendar_signal<? AND valid_until>=?""",
                    signal.version, now, signal.account, signal.version, now)
            }
            true
        }
    }

    companion object {
        const val CONSUMER = "meal-planner-calendar-v1"
        const val TYPE = "user.profile.updated"
        const val SUBJECT = "cookie.events.user.profile.updated.v1"
        private val CALENDAR_FIELDS = setOf("timezone", "assessmentInputs", "created")
    }
}
