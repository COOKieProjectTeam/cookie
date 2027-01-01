package com.cookie.health.messaging

import com.cookie.contracts.assessment.AssessmentKeyUnavailable
import com.cookie.contracts.assessment.AssessmentWire
import com.cookie.health.config.HealthProperties
import com.cookie.health.domain.AssessmentPolicy
import com.cookie.health.persistence.HealthMeasurements
import com.cookie.health.security.AssessmentReceipts
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID

@Component
class InitialWeightConsumer(
    private val store: HealthMeasurements,
    private val receipts: AssessmentReceipts,
    private val properties: HealthProperties,
    private val mapper: ObjectMapper,
    environment: Environment,
) {
    init {
        if (!environment.acceptsProfiles(Profiles.of("dev", "test"))) {
            AssessmentWire.encryptionKeys(properties.assessmentDecryptionKeys, true)
        }
    }

    fun handle(subject: String, data: ByteArray) {
        val request = parse(subject, data)
        store.db.transactions.executeWithoutResult {
            store.db.lock(request.account)
            // DeliverAll can replay weights already committed by the old combined consumer.
            val inserted = store.jdbc.update(
                """INSERT INTO inbox_events(consumer_name,event_id,event_type)
                    SELECT ?,?,? WHERE NOT EXISTS (
                        SELECT FROM inbox_events WHERE consumer_name=? AND event_id=?
                    ) ON CONFLICT DO NOTHING""",
                CONSUMER, request.event, AssessmentWire.INITIAL_WEIGHT, HealthDeletion.CONSUMER, request.event,
            )
            if (inserted == 0 || store.db.deleted(request.account)) return@executeWithoutResult
            val weight = verify(request)
            // A second delivery under a new event ID must not undo an edit or resurrect a deleted weight.
            if (store.jdbc.queryForObject(
                    """SELECT EXISTS(SELECT FROM weight_measurements WHERE user_id=? AND first_weight)
                        OR EXISTS(SELECT FROM goal_versions WHERE user_id=? AND kind='nutrition' AND command_seq IS NOT NULL)""",
                    Boolean::class.java, request.account, request.account,
                ) == true) return@executeWithoutResult
            store.insert(request.account, weight, first = true)
        }
    }

    private fun verify(request: Request): HealthMeasurements.Weight {
        val own = AssessmentWire.encryptionKeys(properties.assessmentDecryptionKeys, true)
        val decrypted = try {
            AssessmentWire.decrypt(own, request.encrypted, mapper)
        } catch (e: AssessmentKeyUnavailable) {
            throw e
        } catch (_: Exception) {
            throw InvalidHealthEvent("invalid_initial_weight_ciphertext")
        }
        val keys = if (properties.receiptVerificationKeys.isBlank()) listOf(receipts.publicKey)
            else AssessmentWire.signingKeys(properties.receiptVerificationKeys)
        val receipt = decrypted.path("receipt").asString("")
        return try {
            require(decrypted.path("accountId").asString() == request.account.toString())
            // Only the acceptance must be in the preview window. Delivery may happen days later.
            val accepted = Instant.parse(decrypted.path("acceptedAt").asString())
            val claims = AssessmentWire.claims(receipt, keys, request.account, accepted)
            require(claims.jwtid == request.receiptId.toString() && claims.getStringClaim("purpose") == "INITIAL")
            val date = LocalDate.parse(claims.getStringClaim("assessmentDate"))
            require(accepted.atZone(ZoneId.of(claims.getStringClaim("timezone"))).toLocalDate() == date)
            val input = decrypted.path("weight")
            require(AssessmentWire.hash(mapper, input, request.receiptId) == claims.getStringClaim("initialWeightHash"))
            val time = OffsetDateTime.parse(input.path("measuredAt").asString())
            require(time.nano % 1000 == 0 && time.year in 1..9999)
            val offset = input.path("measurementOffsetMinutes")
            require(offset.isIntegralNumber && offset.canConvertToInt())
            val value = input.path("currentWeightKg")
            require(value.isNumber && AssessmentPolicy.validWeight(value.decimalValue()))
            HealthMeasurements.Weight(
                UUID.randomUUID(), time, value.decimalValue(), 1, "MANUAL", null, false,
                offset.intValue(), store.measurementDate(time, offset.intValue()),
            )
        } catch (e: AssessmentKeyUnavailable) {
            throw e
        } catch (_: Exception) {
            throw InvalidHealthEvent("invalid_initial_weight_receipt")
        }
    }

    private data class Request(val event: UUID, val account: UUID, val receiptId: UUID, val encrypted: String)

    private fun parse(subject: String, data: ByteArray): Request = try {
        require(subject == SUBJECT && data.size <= AssessmentWire.MAX_INITIAL_WEIGHT_BYTES)
        val event = mapper.readTree(data)
        require(event.path("producer").asString() == "user" && event.path("event_type").asString() == AssessmentWire.INITIAL_WEIGHT)
        val version = event.path("event_version")
        require(version.isIntegralNumber && version.canConvertToInt() && version.intValue() == 1)
        val revision = event.path("aggregate_version")
        require(revision.isIntegralNumber && revision.canConvertToLong() && revision.longValue() > 0)
        require(event.path("aggregate_type").asString() == "user")
        Instant.parse(event.path("occurred_at").asString())
        val payload = event.path("payload")
        val account = payload.uuid("accountId")
        require(event.uuid("aggregate_id") == account)
        val encrypted = payload.path("encryptedPayload")
        require(encrypted.isString && encrypted.stringValue().isNotBlank())
        Request(event.uuid("event_id"), account, payload.uuid("receiptId"), encrypted.stringValue())
    } catch (_: Exception) {
        throw InvalidHealthEvent("invalid_initial_weight_command")
    }

    private fun JsonNode.uuid(field: String): UUID {
        val text = path(field).stringValue()
        return UUID.fromString(text).also { require(it.toString().equals(text, ignoreCase = true)) }
    }

    companion object {
        const val CONSUMER = "health-initial-weight-v1"
        const val SUBJECT = "cookie.events." + AssessmentWire.INITIAL_WEIGHT + ".v1"
    }
}
