package com.cookie.user.persistence

import com.cookie.contracts.assessment.AssessmentKeyUnavailable
import com.cookie.contracts.assessment.AssessmentWire
import com.cookie.user.config.AssessmentKeys
import com.cookie.user.domain.UserFailure
import com.nimbusds.jwt.SignedJWT
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

@Component
class GoalAcceptanceService(private val store: JdbcUserStore, private val keys: AssessmentKeys) {
    private val db get() = store.jdbc
    private val mapper get() = store.mapper

    fun accept(
        account: UUID, key: UUID, purpose: String, receipt: String, input: JsonNode, until: Instant? = null,
    ): JsonNode {
        // Keep the command fingerprint stable across the upgrade. A retry of a
        // committed request succeeds even if the original receipt has expired.
        val command = listOf(receipt, AssessmentWire.hash(mapper, input))
        val response = store.command(account, key, "assessment:$purpose", command, JsonNode::class.java, until) {
            val now = store.clock.instant()
            val preview = verify(account, purpose, receipt, input, now)
            val profile = store.loadProfile(account)
            val revision = db.queryForObject("SELECT goal_revision FROM profiles WHERE user_id=?", Long::class.java, account)!!
            if (profile.onboardingCompleted != (purpose == "RECALC") ||
                profile.version != preview.profileVersion || revision != preview.goalRevision ||
                db.queryForObject("SELECT EXISTS(SELECT FROM accepted_goal_versions WHERE user_id=? AND receipt_id=?)",
                    Boolean::class.java, account, preview.receiptId) == true
            ) stale()

            val result = save(account, input, preview, now, purpose == "INITIAL")
            if (purpose == "INITIAL") requestInitialWeight(account, preview.receiptId, receipt, now, input)
            result
        }
        // An incompatible pre-upgrade assessment never produced a goal.
        if (response.has("error")) stale()
        return response
    }

    private data class Preview(
        val receiptId: UUID, val effectiveFrom: LocalDate, val profileVersion: Long, val goalRevision: Long,
        val assessment: JsonNode,
    )

    private fun stale(): Nothing = throw UserFailure("NEEDS_NEW_PREVIEW", 409)

    private fun verify(account: UUID, purpose: String, receipt: String, input: JsonNode, now: Instant): Preview {
        try {
            val claims = AssessmentWire.claims(receipt, keys.receipt(), account, now)
            val receiptId = UUID.fromString(claims.jwtid)
            val date = LocalDate.parse(claims.getStringClaim("assessmentDate"))
            val zone = ZoneId.of(claims.getStringClaim("timezone"))
            require(purpose == claims.getStringClaim("purpose") && input.path("purpose").asString() == purpose)
            require(claims.getStringClaim("inputHash") == AssessmentWire.hash(mapper, input, receiptId))
            require(input.path("timezone").asString() == zone.id && date == now.atZone(zone).toLocalDate())
            val assessment = AssessmentWire.assessment(mapper, claims, input)
            return Preview(receiptId, date, claims.getLongClaim("profileVersion"), claims.getLongClaim("goalRevision"), assessment)
        } catch (_: AssessmentKeyUnavailable) {
            // Rotation can resolve an unknown key, but never a missing key ID.
            val header = runCatching { SignedJWT.parse(receipt).header }.getOrNull()
            if (header != null && header.keyID.isNullOrBlank()) stale()
            throw UserFailure("ASSESSMENT_KEY_UNAVAILABLE", 503)
        } catch (_: Exception) {
            stale()
        }
    }

    private fun requestInitialWeight(account: UUID, receiptId: UUID, receipt: String, now: Instant, input: JsonNode) {
        val measuredAt = OffsetDateTime.parse(input.path("measuredAt").asString())
        val offset = ZoneOffset.ofTotalSeconds(input.path("measurementOffsetMinutes").asInt() * 60)
        if (measuredAt.withOffsetSameInstant(offset).year !in 1..9999) throw UserFailure("INVALID_REQUEST", 400)
        val command = AssessmentWire.initialWeight(mapper, account, receipt, now, input)
        val encrypted = try {
            AssessmentWire.encrypt(keys.health().first(), command)
        } catch (_: AssessmentKeyUnavailable) {
            throw UserFailure("ASSESSMENT_KEY_UNAVAILABLE", 503)
        }
        store.event(account, AssessmentWire.INITIAL_WEIGHT, store.bump(account), mapOf(
            "accountId" to account, "receiptId" to receiptId, "encryptedPayload" to encrypted,
        ))
    }

    private fun save(account: UUID, input: JsonNode, preview: Preview, now: Instant, initial: Boolean): JsonNode {
        val assessment = preview.assessment
        val outcome = assessment.path("outcome").asString()
        val revision = db.queryForObject(
            """UPDATE profiles SET sex=?,birth_date=?,height_cm=?,activity_level=?,timezone=?,onboarding_completed=true,
                goal_revision=goal_revision+1,profile_version=profile_version+1,updated_at=now()
                WHERE user_id=? RETURNING goal_revision""", Long::class.java,
            input.path("sex").asString(), LocalDate.parse(input.path("birthDate").asString()),
            input.path("heightCm").decimalValue(), input.path("activity").asString(), input.path("timezone").asString(), account,
        )!!
        db.update("DELETE FROM diet_preferences WHERE user_id=?", account)
        val macro = input.path("macroProfile").asString()
        val restrictions = input.path("foodRestrictions").toList().map { it.asString() }
        for (tag in setOf(macro) + restrictions + input.path("dietStyles").toList().map { it.asString() }) {
            db.update("INSERT INTO diet_preferences(user_id,diet_type) VALUES (?,?)", account, tag)
        }
        db.update("DELETE FROM allergies WHERE user_id=?", account)
        for (allergy in input.path("allergies")) db.update("INSERT INTO allergies(user_id,allergen) VALUES (?,?)", account, allergy.asString())

        val reason = assessment.get("reason")?.takeUnless { it.isNull }?.asString()
        val policy = assessment.path("policyVersion").asString()
        val goalId = store.newId()
        val goal = mapper.valueToTree<JsonNode>(buildMap<String, Any> {
            put("id", goalId)
            put("outcome", outcome)
            put("source", "CALCULATED")
            put("revision", revision)
            put("effectiveFrom", preview.effectiveFrom)
            put("policyVersion", policy)
            put("macroProfile", macro)
            put("foodRestrictions", restrictions)
            for (field in listOf("calories", "proteinG", "fatG", "carbsG", "fiberG", "reason")) {
                assessment.get(field)?.takeUnless { it.isNull }?.let { put(field, it) }
            }
            input.get("targetWeightKg")?.takeUnless { it.isNull }?.let { put("targetWeightKg", it) }
            put("weeklyChangeKg", input.path("weeklyChangeKg"))
        })
        val kcal = assessment.path("calories")
        db.update(
            """INSERT INTO accepted_goal_versions(id,user_id,receipt_id,revision,effective_from,accepted_at,policy_version,
                outcome,reason,calorie_low,calorie_center,calorie_high,goal) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb)""",
            goalId, account, preview.receiptId, revision, preview.effectiveFrom, now.atOffset(ZoneOffset.UTC), policy, outcome, reason,
            kcal.get("low")?.asInt(), kcal.get("center")?.asInt(), kcal.get("high")?.asInt(), goal.toString(),
        )
        store.bump(account)
        store.profileEvent(store.loadProfile(account), listOf("onboardingCompleted", "assessmentInputs"))
        store.event(account, "user.goal.changed", store.bump(account), mapOf("userId" to account, "nutritionGoalVersion" to goal), 2)
        val water = hydration(account, preview.effectiveFrom, initial, assessment.path("waterMl").intValue())
        return mapper.valueToTree(mapOf(
            "onboardingCompleted" to true, "outcome" to outcome, "reason" to reason,
            "goalRevision" to revision, "hydrationRevision" to water,
        ).filterValues { it != null })
    }

    private fun hydration(account: UUID, date: LocalDate, initial: Boolean, targetMl: Int): Long {
        val existing = db.queryForObject("SELECT hydration_revision FROM profiles WHERE user_id=?", Long::class.java, account)!!
        if (existing != 0L || !initial) return existing
        val id = store.newId()
        db.update("UPDATE profiles SET hydration_revision=1 WHERE user_id=?", account)
        db.update(
            """INSERT INTO hydration_goal_versions(id,user_id,revision,effective_from,target_ml,source)
                VALUES (?,?,1,?,?,'CALCULATED')""", id, account, date, targetMl,
        )
        store.event(account, "user.hydration_goal.changed", store.bump(account), mapOf(
            "userId" to account, "id" to id, "revision" to 1, "targetMl" to targetMl, "effectiveFrom" to date,
        ))
        return 1
    }
}
