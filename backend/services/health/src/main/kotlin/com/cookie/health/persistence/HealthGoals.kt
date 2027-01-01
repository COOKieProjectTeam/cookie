package com.cookie.health.persistence

import com.cookie.health.HealthFailure
import com.cookie.health.domain.*
import com.cookie.health.generated.model.*
import com.cookie.health.security.AssessmentReceipts
import com.cookie.health.transport.inputs
import com.cookie.health.transport.preview
import com.cookie.user.client.generated.model.HealthProfile
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

@Component
class HealthGoals(
    private val store: HealthMeasurements,
    private val profiles: HealthProfiles,
    private val proofs: AssessmentReceipts,
    private val clock: Clock,
) {
    private val db get() = store.db
    private val jdbc get() = db.jdbc
    private fun HealthProfile.today() = LocalDate.now(clock.withZone(zone(timezone)))
    private fun HealthProfile.accountingDay() = openDay ?: today()
    private fun ledger(user: UUID, writable: Boolean = true): GoalLedger {
        val ledger = GoalLedger(user, store, profiles, writable)
        val profile = ledger.profile
        if (profile.birthDate?.let { it.plusYears(14) > profile.today() } == true)
            throw HealthFailure("MINIMUM_AGE", 403)
        return ledger
    }

    private fun stale(): Nothing = conflict("NEEDS_NEW_PREVIEW")

    private data class Evaluation(
        val basis: AssessmentInputs,
        val result: HealthAssessmentPreview,
        val binding: String,
        val first: HealthMeasurements.Weight?,
        val effective: LocalDate,
    )

    private fun evaluate(user: UUID, ledger: GoalLedger, input: HealthAssessmentInput): Evaluation {
        val profile = ledger.profile
        val date = profile.today()
        val initial = ledger.revision == 0L
        if (profile.profileVersion != input.profileVersion || ledger.revision != input.goalRevision ||
            (input.purpose == HealthAssessmentInput.Purpose.INITIAL) != initial) stale()
        if (input.waterMl != null && (!initial || ledger.waterRevision != 0L)) invalid("waterMl")
        val series = store.readings(user)
        val current = series.lastOrNull()
        val first = if (current == null) {
            if (!initial || jdbc.queryForObject("SELECT EXISTS(SELECT FROM weight_measurements WHERE user_id=? AND first_weight)",
                    Boolean::class.java, user) == true) conflict("MEASUREMENT_REQUIRED")
            val kg = input.currentWeightKg ?: invalid("currentWeightKg")
            val at = input.measuredAt ?: invalid("measuredAt")
            val offset = input.measurementOffsetMinutes ?: invalid("measurementOffsetMinutes")
            store.validateWeight(kg, at)
            HealthMeasurements.Weight(UUID.randomUUID(), at, kg, 1, "MANUAL", null, false,
                offset, store.measurementDate(at, offset))
        } else {
            if (input.currentWeightKg != null || input.measuredAt != null || input.measurementOffsetMinutes != null) stale()
            null
        }
        val basis = profile.inputs(input, current?.kg ?: requireNotNull(first?.valueKg))
        var assessment = AssessmentPolicy.assess(basis, date)
        if (current != null && assessment.outcome == AssessmentOutcome.CALCULATED) {
            when (WeightPolicy.review(basis, date, series)) {
                WeightReview.VERIFY -> conflict("VERIFY_MEASUREMENT")
                WeightReview.PAUSE, WeightReview.MAINTENANCE -> assessment =
                    Assessment(AssessmentOutcome.NO_CALORIE_GOAL, AssessmentReason.OUTSIDE_POLICY_SCOPE, waterMl = input.waterMl)
                else -> Unit
            }
        }
        val result = assessment.preview(date)
        val day = profile.accountingDay()
        val effective = if (assessment.outcome != AssessmentOutcome.CALCULATED ||
            ledger.goals.none { it.outcome == "CALCULATED" }) day else profile.nextDay ?: day.plusDays(1)
        val binding = store.fingerprint(listOf(user, input, basis, profile.timezone, date, effective,
            ledger.measurementVersion, ledger.waterRevision, result))
        return Evaluation(basis, result, binding, first, effective)
    }

    fun preview(user: UUID, input: HealthAssessmentInput): HealthAssessmentPreview = db.forAccount(user) {
        val ledger = ledger(user, writable = false)
        val evaluation = evaluate(user, ledger, input)
        val result = evaluation.result
        if (result.outcome == HealthAssessmentPreview.Outcome.MAINTENANCE_PREVIEW_AVAILABLE) return@forAccount result
        val now = clock.instant().truncatedTo(ChronoUnit.SECONDS)
        val midnight = result.assessmentDate.plusDays(1).atStartOfDay(zone(ledger.profile.timezone)).toInstant()
        val expires = minOf(now.plusSeconds(1800), midnight)
        result.copy(receipt = proofs.proof(user, evaluation.binding, now, expires), expiresAt = expires.atOffset(ZoneOffset.UTC))
    }

    fun accept(user: UUID, key: UUID, command: HealthGoalAcceptance): JsonNode =
        store.command(user, "goal-accept", key, command) {
            val ledger = ledger(user)
            val evaluation = try {
                evaluate(user, ledger, command.input)
            } catch (_: InvalidAssessment) {
                stale()
            } catch (failure: HealthFailure) {
                if (failure.status in setOf(400, 409)) stale()
                throw failure
            }
            val preview = evaluation.result
            proofs.verify(command.receipt, user, evaluation.binding, clock.instant())
            if (preview.outcome == HealthAssessmentPreview.Outcome.MAINTENANCE_PREVIEW_AVAILABLE) stale()
            if (command.acceptWithoutNumbers != (preview.outcome == HealthAssessmentPreview.Outcome.NO_CALORIE_GOAL))
                invalid("acceptWithoutNumbers")
            // If today's program has become inapplicable, retire it before scheduling its replacement.
            if (evaluation.effective > ledger.profile.accountingDay()) recheck(user, ledger)
            val numeric = preview.outcome == HealthAssessmentPreview.Outcome.CALCULATED
            val goal = store.json(mapOf(
                "assessmentDate" to preview.assessmentDate,
                "id" to UUID.randomUUID(), "revision" to ledger.revision + 1, "effectiveFrom" to evaluation.effective,
                "outcome" to preview.outcome.value, "policyVersion" to preview.policyVersion,
                "macroProfile" to "BALANCED", "source" to if (command.input.manual == null) "CALCULATED" else "MANUAL",
                "personalOnly" to preview.personalOnly, "reason" to preview.reason?.value, "calories" to preview.calories,
                "proteinG" to preview.proteinG, "fatG" to preview.fatG, "carbsG" to preview.carbsG, "fiberG" to preview.fiberG,
                "targetWeightKg" to command.input.targetWeightKg?.takeIf { numeric },
                "weeklyChangeKg" to command.input.weeklyChangeKg.takeIf { numeric },
            ).filterValues { it != null })
            evaluation.first?.let { store.insert(user, it, first = true) }
            val water = command.input.waterMl?.let { ledger.water(it, ledger.profile.accountingDay()) }
            ledger.record(goal, evaluation.basis, water)
            state(ledger)
        }

    fun water(user: UUID, key: UUID, command: HealthWaterCommand): JsonNode =
        store.command(user, "goal-water", key, command) {
            val ledger = ledger(user)
            if (ledger.waterRevision != command.hydrationRevision) conflict("VERSION_CONFLICT")
            if (ledger.revision == 0L) conflict("HEALTH_GOAL_REQUIRED")
            AssessmentPolicy.validateWater(command.targetMl)
            ledger.record(water = ledger.water(command.targetMl, ledger.profile.accountingDay()))
            state(ledger, recheck(user, ledger))
        }

    fun history(user: UUID, before: Long?, limit: Int): JsonNode = db.forAccount(user, write = true) {
        if (limit !in 1..100 || before != null && before < 1) invalid("pagination")
        val ledger = ledger(user)
        val revisions = (ledger.goals + ledger.waters).map { it.revision }.distinct()
            .filter { before == null || it < before }.sortedDescending()
        val page = revisions.take(limit).toSet()
        store.json(mapOf("items" to ledger.goals.asReversed().filter { it.revision in page },
            "hydration" to ledger.waters.asReversed().filter { it.revision in page },
            "nextBefore" to if (revisions.size > limit) revisions[limit - 1] else null))
    }

    fun current(user: UUID): JsonNode = db.forAccount(user, write = true) {
        val ledger = ledger(user)
        state(ledger, recheck(user, ledger))
    }

    private fun state(ledger: GoalLedger, review: WeightReview = WeightReview.ACTIVE): JsonNode {
        val day = ledger.profile.accountingDay()
        val latest = ledger.goals.lastOrNull()
        val step = when {
            ledger.profile.birthDate == null || ledger.profile.heightCm == null ||
                ledger.profile.sex == null || ledger.profile.activity == null -> "PROFILE"
            latest == null -> "HEALTH_GOAL"
            review != WeightReview.ACTIVE -> review.name
            latest.outcome == "PAUSED" -> latest.path("reason").asString()
            latest.outcome == "LEGACY_POINT" -> "RECALCULATE"
            else -> "DONE"
        }
        return store.json(mapOf(
            "profileVersion" to ledger.profile.profileVersion, "goalRevision" to ledger.revision,
            "hydrationRevision" to ledger.waterRevision, "nextStep" to step,
            "onboardingCompleted" to ledger.hasAcceptedGoal,
            "goal" to ledger.goals.applicable(day), "latest" to latest,
            "hydration" to ledger.hydration(day)?.takeIf { it.path("targetMl").asInt() in 1..9999 },
        ))
    }

    private fun ageGroup(birth: LocalDate, day: LocalDate) =
        listOf(14, 18, 19, 20).count { birth.plusYears(it.toLong()) <= day }

    private fun recheck(user: UUID, ledger: GoalLedger): WeightReview {
        val profile = ledger.profile
        val date = profile.today()
        val next = date.plusDays(1).atStartOfDay(zone(profile.timezone)).toOffsetDateTime()
        jdbc.update("UPDATE goal_reviews SET due_at=? WHERE user_id=?", next, user)
        val latest = ledger.goals.lastOrNull() ?: return WeightReview.ACTIVE
        val current = ledger.goals.applicable(profile.accountingDay())
        val readings by lazy { store.readings(user) }
        var advisory = WeightReview.ACTIVE
        // A scheduled goal must never shadow a risk in the program that is still in effect.
        for (goal in listOfNotNull(current, latest).distinctBy { it.revision }) {
            if (goal.outcome != "CALCULATED" && (goal !== latest || goal.outcome != "PAUSED")) continue
            val basis = ledger.bases[goal.revision]
            val assessed = goal.get("assessmentDate")?.takeIf { it.isString }?.let { LocalDate.parse(it.asString()) } ?: goal.effective
            val changed = basis == null || goal.path("policyVersion").asString() != AssessmentPolicy.VERSION ||
                    profile.sex != basis.sex.name || profile.birthDate != basis.birthDate ||
                    profile.heightCm?.toBigDecimal()?.compareTo(basis.heightCm) != 0 || profile.activity != basis.activity.name ||
                    ageGroup(basis.birthDate, assessed) != ageGroup(basis.birthDate, date)
            var review = if (changed) WeightReview.RECALCULATE else WeightPolicy.review(requireNotNull(basis), date, readings)
            // A weight-only reminder must not invalidate an otherwise applicable program.
            if (!changed && review == WeightReview.RECALCULATE && goal.outcome == "CALCULATED") {
                advisory = review
                continue
            }
            // Never restart a paused program after a correction or deletion without new consent.
            if (review == WeightReview.ACTIVE && goal.outcome == "PAUSED") review = WeightReview.RECALCULATE
            if (review == WeightReview.ACTIVE) continue
            if (goal.outcome != "PAUSED" || goal.path("reason").asString() != review.name) {
                ledger.record(store.json(mapOf(
                    "id" to UUID.randomUUID(), "revision" to ledger.revision + 1, "effectiveFrom" to profile.accountingDay(),
                    "outcome" to "PAUSED", "reason" to review.name, "source" to "CALCULATED",
                    "assessmentDate" to assessed, "policyVersion" to goal.path("policyVersion").asString("legacy"),
                )), basis)
            }
            return review
        }
        return advisory
    }

    @Scheduled(fixedDelay = 1000)
    fun reviewPending() {
        // Lease one item. Neither a missing profile nor a failed network read can starve other accounts.
        val user = jdbc.query("""WITH candidate AS (
            SELECT user_id FROM goal_reviews r WHERE due_at<=now() AND (
                (r.import_pending AND NOT r.imported) OR EXISTS
                (SELECT FROM goal_versions v WHERE v.user_id=r.user_id AND kind='nutrition'))
            ORDER BY due_at FOR UPDATE SKIP LOCKED LIMIT 1)
            UPDATE goal_reviews r SET due_at=now()+interval '1 minute' FROM candidate c
            WHERE r.user_id=c.user_id RETURNING r.user_id""", { row, _ -> row.uuid("user_id") }).singleOrNull() ?: return
        try {
            db.forAccount(user, write = true) {
                recheck(user, GoalLedger(user, store, profiles, writable = true))
            }
        } catch (_: HealthFailure) {
            // Lease expiry retries dependency failures. Account deletion erases the job.
        }
    }

    fun planning(user: UUID, start: LocalDate, until: Instant): Pair<Boolean, Map<LocalDate, Map<String, Any?>>> =
        db.forAccount(user, write = true) {
            if (clock.instant() >= until) throw HealthFailure("PLANNING_DENIED", 403)
            val ledger = ledger(user)
            recheck(user, ledger)
            if (clock.instant() >= until) throw HealthFailure("PLANNING_DENIED", 403)
            val targets = buildMap {
                for (offset in 0L..6L) {
                    val day = start.plusDays(offset)
                    val goal = ledger.goals.applicable(day) ?: continue
                    if (goal.outcome != "CALCULATED" || goal.path("personalOnly").asBoolean(false)) continue
                    put(day, goal.properties().associate { it.key to it.value })
                }
            }
            ledger.hasAcceptedGoal to targets
        }
}
