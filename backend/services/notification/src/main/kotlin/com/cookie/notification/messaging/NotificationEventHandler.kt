package com.cookie.notification.messaging

import com.cookie.notification.application.ports.DeliveryQueue
import com.cookie.notification.domain.ReminderPolicy
import com.cookie.notification.persistence.JdbcNotificationRepository
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

class InvalidNotificationEvent(val reason: String) : RuntimeException(reason)

@Component
class NotificationEventHandler(
    private val jdbc: JdbcTemplate,
    private val transactions: TransactionTemplate,
    private val repository: JdbcNotificationRepository,
    private val deliveries: DeliveryQueue,
    private val mapper: ObjectMapper,
) {
    fun handle(subject: String, data: ByteArray) {
        val event = try { mapper.readTree(data) } catch (_: Exception) { throw InvalidNotificationEvent("invalid_json") }
        val id = uuid(event,"event_id")
        val type = text(event,"event_type")
        val version = event.path("event_version")
        if (!version.isIntegralNumber || !version.canConvertToInt()) invalid("unsupported_event_version")
        val wireVersion = version.intValue()
        if (wireVersion != 1 && (wireVersion != 2 || type !in VERSION_TWO_TYPES)) invalid("unsupported_event_version")
        if (subject != "cookie.events.$type.v$wireVersion") invalid("subject_mismatch")
        val expectedProducer = PRODUCERS[type] ?: invalid("unsupported_event_type")
        if (text(event,"producer") != expectedProducer) invalid("producer_mismatch")
        text(event,"aggregate_type")
        val aggregateId = text(event,"aggregate_id")
        val occurredAt = instant(event,"occurred_at")
        val payload = event.path("payload")
        if (!payload.isObject) invalid("invalid_payload")
        val userId = if (type == "notification.email.requested") null else uuid(payload,if (type == "account.deletion.requested") "accountId" else "userId")
        val projection = when(type) {
            "account.activated", "account.deletion.requested", "notification.email.requested" -> null
            else -> validateProjection(type,event,payload,wireVersion)
        }
        if(type == "notification.email.requested") {
            if (text(payload,"template") != "EMAIL_VERIFICATION") invalid("unsupported_template")
            text(payload,"encryptedPayload")
            instant(payload,"expiresAt")
            try { UUID.fromString(aggregateId) } catch (_: Exception) { invalid("invalid_registration_attempt") }
        }
        if(type == "account.deletion.requested") { uuid(payload,"deletionRequestId"); instant(payload,"requestedAt") }
        transactions.executeWithoutResult {
            userId?.let(repository::lockUser)
            val added = jdbc.update("INSERT INTO inbox_events(consumer_name,event_id,event_type) VALUES (?,?,?) ON CONFLICT DO NOTHING",CONSUMER,id,type)
            if(added == 0) return@executeWithoutResult
            if(userId != null && repository.isDeleted(userId)) return@executeWithoutResult
            when(type) {
                "notification.email.requested" -> {
                    val expiresAt = instant(payload,"expiresAt")
                    if(expiresAt.isAfter(repository.now())) deliveries.enqueueEmail(id,UUID.fromString(aggregateId),text(payload,"encryptedPayload"),expiresAt,occurredAt)
                }
                "account.deletion.requested" -> deleteAccount(requireNotNull(userId),payload)
                "account.activated" -> repository.ensureSettings(requireNotNull(userId))
                else -> {
                    val projectionValue = requireNotNull(projection)
                    repository.ensureSettings(requireNotNull(userId))
                    val updated = jdbc.update("""INSERT INTO event_projections(kind,user_id,entity_id,version,payload,deleted) VALUES (?,?,?,?,?::jsonb,?)
                        ON CONFLICT(kind,user_id,entity_id) DO UPDATE SET version=EXCLUDED.version,payload=EXCLUDED.payload,deleted=EXCLUDED.deleted,updated_at=clock_timestamp()
                        WHERE (event_projections.version < EXCLUDED.version
                           OR (event_projections.kind='PROGRESS' AND EXCLUDED.payload->>'wireVersion'='2'
                               AND COALESCE(event_projections.payload->>'wireVersion','1')='1'))
                        AND NOT (event_projections.kind='PROGRESS' AND EXCLUDED.payload->>'wireVersion'='1'
                            AND COALESCE(event_projections.payload->>'wireVersion','1')='2')""",
                        projectionValue.kind,userId,projectionValue.key,projectionValue.version,mapper.writeValueAsString(minimalPayload(type,payload,wireVersion)),projectionValue.deleted)
                    if(updated > 0) {
                        if (projectionValue.kind=="PLANNER" && !projectionValue.deleted) {
                            repository.reconcilePlannerExpiry(userId,text(payload,"kind"),text(payload,"cycleKey"),
                                instant(payload,"expiresAt"))
                        }
                        if(type=="user.profile.updated") {
                            val locale=payload.path("locale").takeIf { it.isString }?.stringValue()?.substringBefore('-')?.lowercase()
                            if(locale in setOf("ru","en")) jdbc.update("UPDATE settings SET locale=?,updated_at=clock_timestamp() WHERE user_id=? AND NOT locale_overridden",locale,userId)
                        }
                        repository.dirty(userId,repository.now())
                    }
                }
            }
        }
    }

    private fun deleteAccount(userId: UUID,payload: JsonNode) {
        jdbc.update("INSERT INTO account_tombstones(user_id,deletion_request_id,deleted_at) VALUES (?,?,?) ON CONFLICT DO NOTHING",userId,uuid(payload,"deletionRequestId"),Timestamp.from(instant(payload,"requestedAt")))
        deliveries.cancelUser(userId)
        listOf("push_devices","settings","event_projections","reminder_deadlines","reminder_occurrences").forEach { table -> jdbc.update("DELETE FROM $table WHERE user_id=?",userId) }
    }

    private fun validateProjection(type: String,event: JsonNode,payload: JsonNode,wireVersion: Int): Projection {
        val versionNode = event.path("aggregate_version")
        if(!versionNode.isIntegralNumber || !versionNode.canConvertToLong() || versionNode.longValue() <= 0) invalid("missing_aggregate_version")
        val version = versionNode.longValue()
        return when(type) {
            "meal.plan.notification.changed" -> {
                val key = uuid(payload,"intentId")
                if (uuid(event,"aggregate_id")!=key || text(event,"aggregate_type")!="notification_intent")
                    invalid("invalid_intent")
                val kind = runCatching { com.cookie.notification.domain.ReminderKind.valueOf(text(payload,"kind")) }
                    .getOrNull()
                if (kind?.planning != true || text(payload,"cycleKey").length !in 1..160 ||
                    instant(payload,"notBefore") >= instant(payload,"expiresAt")) invalid("invalid_intent")
                Projection("PLANNER",key.toString(),version,!boolean(payload,"active"))
            }
            "user.profile.updated" -> {
                // Notification settings are the sole scheduling timezone authority.
                if(payload.has("locale") && !payload.path("locale").isNull) text(payload,"locale")
                Projection("PROFILE",uuid(payload,"userId").toString(),version,false)
            }
            "nutrition.meal.created", "nutrition.meal.updated", "nutrition.meal.deleted" -> {
                val deleted = type.endsWith("deleted")
                val key = uuid(payload,"mealId").toString()
                if(!deleted) instant(payload,"eatenAt")
                Projection("MEAL",key,version,deleted)
            }
            "nutrition.water.changed" -> {
                val date = date(payload,"localDate")
                number(payload,"totalMl",false,true)
                val latest = nullableInstant(payload, "lastConsumedAt")
                if (payload.has("hourlyConsumptionTimes")) validateWaterTimes(payload, date, latest)
                Projection("WATER",date.toString(),version,false)
            }
            "health.weight.changed" -> {
                val key = uuid(payload,"measurementId").toString()
                val deleted = boolean(payload,"deleted")
                if(!deleted) {
                    instant(payload,"measuredAt")
                    number(payload,"valueKg",false,false)
                    if (wireVersion == 2) {
                        if (!payload.has("measurementLocalDate")) invalid("missing_measurementLocalDate")
                        if (!payload.path("measurementLocalDate").isNull) date(payload, "measurementLocalDate")
                        if (text(payload, "source") !in setOf("MANUAL", "APPLE_HEALTH", "HEALTH_CONNECT")) invalid("invalid_weight_source")
                    }
                }
                Projection("WEIGHT",key,version,deleted)
            }
            "progress.day.updated" -> {
                val day = date(payload,"localDate")
                val zone = text(payload,"timezone")
                if(zone !in ZoneId.getAvailableZoneIds()) invalid("invalid_timezone")
                val calories = payload.path("calories")
                val water = payload.path("water")
                if(!calories.isObject || !water.isObject) invalid("incomplete_progress_snapshot")
                number(calories,"consumed",true,false)
                if (wireVersion == 1) {
                    number(calories,"target",true,false)
                    if (!calories.has("unlimitedCalories") || (!calories.path("unlimitedCalories").isNull &&
                            !calories.path("unlimitedCalories").isBoolean)) invalid("invalid_unlimited_calories")
                } else {
                    val goalState = text(calories,"goalState")
                    if (goalState !in setOf("RANGE","NO_CALORIE_GOAL")) invalid("invalid_goal_state")
                    boolean(calories,"cheatDay")
                    number(calories,"low",true,false)
                    number(calories,"high",true,false)
                    if (goalState == "RANGE") {
                        uuid(calories,"goalId")
                        val revision = calories.path("goalRevision")
                        if (!revision.isIntegralNumber || !revision.canConvertToLong() || revision.longValue() <= 0) invalid("invalid_goal_revision")
                        val low = calories.path("low")
                        val high = calories.path("high")
                        if (!low.isNumber || !high.isNumber || low.decimalValue().signum() <= 0 ||
                            low.decimalValue() > high.decimalValue()) invalid("invalid_goal_range")
                    } else if (!calories.path("low").isNull || !calories.path("high").isNull) {
                        invalid("unexpected_goal_range")
                    }
                }
                number(water,"consumedMl",true,true); number(water,"targetMl",true,true)
                if (wireVersion == 2 && water.has("reminderSuppressionFrom")) {
                    val from = instant(water, "reminderSuppressionFrom")
                    val consumed = water.path("consumedMl").takeIf { it.isIntegralNumber }?.intValue()
                    val target = water.path("targetMl").takeIf { it.isIntegralNumber }?.intValue()
                    val localDate = try { from.atZone(ZoneId.of(zone)).toLocalDate() }
                        catch (_: java.time.DateTimeException) { invalid("invalid_reminderSuppressionFrom") }
                    if (localDate != day || !ReminderPolicy.waterGoalReached(consumed, target))
                        invalid("invalid_reminderSuppressionFrom")
                }
                Projection("PROGRESS","$zone:$day",version,false)
            }
            else -> invalid("unsupported_event_type")
        }
    }
    private fun validateWaterTimes(payload: JsonNode, date: LocalDate, latest: Instant?) {
        val times = payload.path("hourlyConsumptionTimes")
        val total = payload.path("totalMl").intValue()
        fun malformed(): Nothing = invalid("invalid_hourlyConsumptionTimes")
        // Local dates may mix timezones. Even at offsets +/-18h, there are at most
        // 60 distinct UTC hours, each with a first and a last timestamp.
        if (date.year !in 1..9999 || !times.isArray || times.size() > 120 || times.size() > total) malformed()
        val start = date.atStartOfDay().toInstant(ZoneOffset.MAX)
        val end = date.plusDays(1).atStartOfDay().toInstant(ZoneOffset.MIN)
        val instants = times.asSequence().map { value ->
            if (!value.isString) malformed()
            val at = try { Instant.parse(value.stringValue()) } catch (_: java.time.DateTimeException) { malformed() }
            if (at < start || at >= end) malformed()
            at
        }.toList()
        if (instants.zipWithNext().any { (a, b) -> a >= b }) malformed()
        if (instants.groupingBy { it.truncatedTo(ChronoUnit.HOURS) }.eachCount().values.any { it > 2 }) malformed()
        if (instants.isEmpty() != (total == 0)) malformed()
        if (instants.lastOrNull() != latest) malformed()
    }

    private fun minimalPayload(type:String,payload:JsonNode,wireVersion:Int):JsonNode {
        val fields=when(type) {
            "meal.plan.notification.changed" -> listOf("kind","cycleKey","notBefore","expiresAt")
            "user.profile.updated" -> listOf("userId","locale")
            "nutrition.meal.created","nutrition.meal.updated" -> listOf("mealId","userId","eatenAt")
            "nutrition.meal.deleted" -> listOf("mealId","userId")
            "nutrition.water.changed" -> listOf("userId","localDate","totalMl","lastConsumedAt","hourlyConsumptionTimes")
            "health.weight.changed" -> if(payload.path("deleted").booleanValue()) listOf("measurementId","userId","deleted") else listOf("measurementId","userId","deleted","measuredAt")
            "progress.day.updated" -> listOf("userId","localDate","timezone")
            else -> emptyList()
        }
        val result=mapper.createObjectNode()
        fields.forEach { field -> if(payload.has(field)) result.set(field,payload.path(field)) }
        if(type=="progress.day.updated") {
            val calories=mapper.createObjectNode()
            val input = payload.path("calories")
            calories.set("consumed", input.path("consumed"))
            if (wireVersion == 2) {
                listOf("low","high","goalId","goalRevision","goalState").forEach { field ->
                    if (input.has(field)) calories.set(field, input.path(field))
                }
                calories.set("unlimitedCalories", input.path("cheatDay"))
            }
            result.put("wireVersion", wireVersion)
            val water=mapper.createObjectNode()
            listOf("consumedMl","targetMl").forEach { water.set(it,payload.path("water").path(it)) }
            if (wireVersion == 2 && payload.path("water").has("reminderSuppressionFrom")) {
                water.set("reminderSuppressionFrom", payload.path("water").path("reminderSuppressionFrom"))
            }
            result.set("calories",calories); result.set("water",water)
        }
        return result
    }
    private data class Projection(val kind:String,val key:String,val version:Long,val deleted:Boolean)
    private fun text(node:JsonNode,name:String):String { val value=node.path(name); if(!value.isString || value.stringValue().isBlank()) invalid("invalid_$name"); return value.stringValue() }
    private fun uuid(node:JsonNode,name:String):UUID = try { UUID.fromString(text(node,name)) } catch (_: IllegalArgumentException) { invalid("invalid_$name") }
    private fun instant(node:JsonNode,name:String):Instant = try { Instant.parse(text(node,name)) } catch (_: java.time.DateTimeException) { invalid("invalid_$name") }
    private fun nullableInstant(node: JsonNode, name: String): Instant? {
        if (!node.has(name)) invalid("missing_$name")
        return if (node.path(name).isNull) null else instant(node, name)
    }
    private fun date(node:JsonNode,name:String):LocalDate = try { LocalDate.parse(text(node,name)) } catch (_: java.time.DateTimeException) { invalid("invalid_$name") }
    private fun boolean(node:JsonNode,name:String):Boolean { if(!node.path(name).isBoolean) invalid("invalid_$name"); return node.path(name).booleanValue() }
    private fun number(node:JsonNode,name:String,nullable:Boolean,integer:Boolean) {
        val value=node.path(name)
        if(nullable && value.isNull) return
        if(!value.isNumber || (integer && (!value.isIntegralNumber || !value.canConvertToInt())) || value.decimalValue().signum()<0) invalid("invalid_$name")
    }
    private fun invalid(reason:String):Nothing = throw InvalidNotificationEvent(reason)
    companion object {
        const val CONSUMER="notification-v1"
        val PRODUCERS=mapOf(
            "meal.plan.notification.changed" to "meal_planner",
            "account.activated" to "identity","account.deletion.requested" to "identity","notification.email.requested" to "identity",
            "nutrition.meal.created" to "nutrition","nutrition.meal.updated" to "nutrition","nutrition.meal.deleted" to "nutrition","nutrition.water.changed" to "nutrition",
            "health.weight.changed" to "health","user.profile.updated" to "user","progress.day.updated" to "progress")
        private val VERSION_TWO_TYPES = setOf("progress.day.updated", "health.weight.changed")
        val SUBJECTS = PRODUCERS.keys.map { "cookie.events.$it.v1" } + VERSION_TWO_TYPES.map { "cookie.events.$it.v2" }
    }
}
