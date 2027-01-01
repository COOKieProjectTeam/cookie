package com.cookie.health

import com.cookie.health.config.HealthProperties
import com.cookie.health.domain.InvalidAssessment
import com.cookie.health.generated.model.HealthAssessmentInput
import com.cookie.health.generated.model.HealthGoalAcceptance
import com.cookie.health.generated.model.HealthManualTargets
import com.cookie.health.generated.model.HealthNutritionTarget
import com.cookie.health.generated.model.HealthWaterCommand
import com.cookie.health.messaging.HealthDeletion
import com.cookie.health.persistence.HealthDatabase
import com.cookie.health.persistence.HealthGoals
import com.cookie.health.persistence.HealthImports
import com.cookie.health.persistence.HealthMeasurements
import com.cookie.health.persistence.HealthProfiles
import com.cookie.health.security.AssessmentReceipts
import com.cookie.user.client.generated.model.HealthProfile
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.mock.env.MockEnvironment
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@Tag("integration")
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HealthGoalPersistenceTest {
    companion object {
        @Container @JvmStatic val postgres = PostgreSQLContainer("postgres:18.6-alpine3.24")
    }

    private val now = Instant.parse("2026-11-18T12:00:00Z")
    private val day = LocalDate.of(2026, 11, 18)
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val mapper = JsonMapper.builder().findAndAddModules().build()
    private val signing = AssessmentReceipts(HealthProperties(), MockEnvironment().apply { setActiveProfiles("test") }, mapper)
    private val legacy = UUID.randomUUID()
    private lateinit var db: HealthDatabase
    private lateinit var store: HealthMeasurements

    @BeforeAll
    fun upgrade() {
        val admin = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
        val owner = JdbcTemplate(admin)
        owner.execute("CREATE ROLE health_app LOGIN PASSWORD 'test-only-runtime'")
        Flyway.configure().dataSource(admin).target("6").load().migrate()
        owner.update("""INSERT INTO weight_measurements(user_id,id,source,first_weight,version,value_kg,measured_at)
            VALUES (?,?,'MANUAL',true,1,85,'2026-11-17T00:00:00Z')""", legacy, UUID.randomUUID())
        Flyway.configure().dataSource(admin).load().migrate()
        val runtime = DriverManagerDataSource(postgres.jdbcUrl, "health_app", "test-only-runtime")
        db = HealthDatabase(JdbcTemplate(runtime), TransactionTemplate(DataSourceTransactionManager(runtime)))
        store = HealthMeasurements(db, mapper, clock)
    }

    private inner class Account(val user: UUID = UUID.randomUUID()) {
        var profile = HealthProfile(
            accountId = user, profileVersion = 2, timezone = "UTC", onboardingCompleted = false,
            legacyGoals = emptyList(), legacyHydration = emptyList(), sex = "MALE", birthDate = day.minusYears(30),
            heightCm = 180.0, activity = "INACTIVE",
        )
        var unavailable = false
        var reads = 0
        val profiles = HealthProfiles { account, history ->
            check(user == account)
            if (unavailable) throw HealthFailure("PROFILE_UNAVAILABLE", 503)
            if (history) reads++
            if (history) profile else profile.copy(legacyGoals = emptyList(), legacyHydration = emptyList())
        }
        fun at(instant: Instant) = HealthGoals(store, profiles, signing, Clock.fixed(instant, ZoneOffset.UTC))
        val goals = at(now)
        val initial = HealthAssessmentInput(
            HealthAssessmentInput.Purpose.INITIAL, 2, 0, "-0.25".toBigDecimal(), false,
            currentWeightKg = 85.toBigDecimal(), measuredAt = now.minusSeconds(3600).atOffset(ZoneOffset.UTC),
            measurementOffsetMinutes = 0, targetWeightKg = 75.toBigDecimal(),
        )
        val existing = initial.copy(currentWeightKg = null, measuredAt = null, measurementOffsetMinutes = null)
        val recalc = existing.copy(purpose = HealthAssessmentInput.Purpose.RECALC, goalRevision = 1)
        fun command(input: HealthAssessmentInput = initial, withoutNumbers: Boolean = false) =
            HealthGoalAcceptance(input, requireNotNull(goals.preview(user, input).receipt), withoutNumbers)
        fun accept(command: HealthGoalAcceptance = command(), key: UUID = UUID.randomUUID()) = goals.accept(user, key, command)
        fun count(table: String) = db.jdbc.queryForObject("SELECT count(*) FROM $table WHERE user_id=?", Int::class.java, user)
        fun events() = db.jdbc.queryForList(
            "SELECT payload::text FROM outbox_events WHERE user_id=? AND event_type='health.goal.changed' ORDER BY aggregate_version",
            String::class.java, user,
        ).map { mapper.readTree(it) }
        fun state() = goals.current(user)
        fun rows() = store.readings(user)
        fun plans() = goals.planning(user, day, now.plusSeconds(60)).second
        fun weightId() = requireNotNull(db.jdbc.queryForObject(
            "SELECT id FROM weight_measurements WHERE user_id=? AND NOT deleted", UUID::class.java, user,
        ))
    }

    private fun failure(code: String, action: () -> Unit) {
        assertThatThrownBy { action() }.isInstanceOf(HealthFailure::class.java).hasMessage(code)
    }

    @Test
    fun previewIsReadOnlyAndConcurrentCommitIsReplayableEvenDuringOutage(): Unit = with(Account()) {
        val key = UUID.randomUUID()
        val command = command(initial.copy(waterMl = 2100))
        val tables = listOf("goal_versions", "goal_reviews", "outbox_events", "command_receipts", "weight_measurements")
        tables.forEach { assertThat(count(it)).isZero() }
        db.transactions.executeWithoutResult { tx ->
            accept(command, key)
            tx.setRollbackOnly()
        }
        tables.forEach { assertThat(count(it)).isZero() }
        val start = CountDownLatch(1)
        val attempts = List(3) { CompletableFuture.supplyAsync { start.await(); accept(command, key) } }
        start.countDown()
        val results = attempts.map { it.get(10, TimeUnit.SECONDS) }
        val fingerprint = store.fingerprint(results.first())
        results.forEach { assertThat(store.fingerprint(it)).isEqualTo(fingerprint) }
        assertThat(results.first().path("nextStep").asString()).isEqualTo("DONE")
        assertThat(results.first().path("onboardingCompleted").asBoolean()).isTrue()
        assertThat(events().single().path("hydrationGoalVersion").path("targetMl").asInt()).isEqualTo(2100)
        assertThat(events().single().path("nutritionGoalVersion").path("revision").asLong()).isEqualTo(1)
        assertThat(count("outbox_events")).isEqualTo(2)
        assertThat(count("command_receipts")).isOne()
        assertThat(rows()).hasSize(1)
        failure("NEEDS_NEW_PREVIEW") { accept(command) }
        failure("IDEMPOTENCY_CONFLICT") { accept(command.copy(acceptWithoutNumbers = true), key) }
        unavailable = true
        assertThat(store.fingerprint(at(now.plusSeconds(86400)).accept(user, key, command))).isEqualTo(fingerprint)
        failure("PROFILE_UNAVAILABLE") { state() }
    }

    @Test
    fun proofBindsOwnerDayExpiryAndInputs(): Unit = with(Account()) {
        val command = command()
        val other = Account()
        failure("NEEDS_NEW_PREVIEW") { other.accept(command) }
        failure("NEEDS_NEW_PREVIEW") { accept(command.copy(input = initial.copy(targetWeightKg = 74.toBigDecimal()))) }
        failure("NEEDS_NEW_PREVIEW") { at(now.plusSeconds(1800)).accept(user, UUID.randomUUID(), command) }
        val midnight = Instant.parse("2026-11-19T00:00:00Z")
        val preview = at(midnight.minusSeconds(60)).preview(user, initial)
        assertThat(preview.expiresAt?.toInstant()).isEqualTo(midnight)
        failure("NEEDS_NEW_PREVIEW") {
            at(midnight).accept(user, UUID.randomUUID(), command.copy(receipt = requireNotNull(preview.receipt)))
        }
        assertThat(events()).isEmpty()
        assertThat(other.events()).isEmpty()
        assertThat(rows()).isEmpty()
    }

    @Test
    fun changedProfileAndEditedOrRemovedObservationRequireNewPreview(): Unit = with(Account()) {
        val original = command()
        profile = profile.copy(profileVersion = 3, heightCm = 182.0)
        failure("NEEDS_NEW_PREVIEW") { accept(original) }
        val input = existing.copy(profileVersion = 3)
        store.addManual(user, UUID.randomUUID(), 85.toBigDecimal(), now.atOffset(ZoneOffset.UTC), 0)
        val weight = weightId()
        val first = command(input)
        store.editManual(user, weight, 1, UUID.randomUUID(), 74.toBigDecimal(), null, null)
        failure("NEEDS_NEW_PREVIEW") { accept(first) }
        store.editManual(user, weight, 2, UUID.randomUUID(), 85.toBigDecimal(), null, null)
        failure("NEEDS_NEW_PREVIEW") { accept(first) }
        val fresh = command(input)
        store.deleteManual(user, weight, 3, UUID.randomUUID())
        failure("NEEDS_NEW_PREVIEW") { accept(fresh) }
        assertThat(events()).isEmpty()
    }

    @Test
    fun historyMigratesOnceAndNewRevisionsDoNotOverwriteExistingWeightOrWater(): Unit = with(Account(legacy)) {
        val point = """{"id":"${UUID.randomUUID()}","revision":1,"effectiveFrom":"2026-09-01",
            "outcome":"LEGACY_POINT","calories":{"kind":"LEGACY_POINT","center":2000}}"""
        val keto = """{"id":"${UUID.randomUUID()}","revision":2,"effectiveFrom":"2026-10-01",
            "outcome":"CALCULATED","macroProfile":"KETO","carbsG":{"kind":"UPPER_LIMIT","high":30}}"""
        val water = """{"id":"${UUID.randomUUID()}","revision":1,"effectiveFrom":"2026-10-01","targetMl":1800}"""
        profile = profile.copy(legacyGoals = listOf(point, keto), legacyHydration = listOf(water), onboardingCompleted = true)
        assertThat(db.jdbc.queryForObject("SELECT import_pending FROM goal_reviews WHERE user_id=?", Boolean::class.java, user)).isTrue()
        val first = goals.history(user, null, 1)
        assertThat(first.path("items").single().path("macroProfile").asString()).isEqualTo("KETO")
        val second = goals.history(user, first.path("nextBefore").asLong(), 1)
        assertThat(second.path("items").single().path("calories").path("center").asInt()).isEqualTo(2000)
        assertThat(second.path("hydration").single().path("targetMl").asInt()).isEqualTo(1800)
        assertThat(reads).isOne()
        assertThat(events()).isEmpty()
        assertThat(plans()).isEmpty()
        val revision = state().path("goalRevision").asLong()
        val result = accept(command(recalc.copy(goalRevision = revision)))
        assertThat(result.path("goalRevision").asLong()).isEqualTo(revision + 1)
        assertThat(result.path("hydration").path("targetMl").asInt()).isEqualTo(1800)
        assertThat(rows().single().kg).isEqualByComparingTo("85")
        assertThat(reads).isOne()
        assertThatThrownBy { db.jdbc.update("UPDATE goal_versions SET revision=999 WHERE user_id=?", user) }
            .isInstanceOf(DataAccessException::class.java)
        assertThat(db.jdbc.update("DELETE FROM goal_versions WHERE user_id=?", user)).isZero()
    }

    @Test
    fun manualPointsStayPersonalAndNonNumericRequiresConsent(): Unit = with(Account()) {
        fun point(value: Int) = HealthNutritionTarget(HealthNutritionTarget.Kind.POINT, center = value.toBigDecimal())
        val targets = HealthManualTargets(point(2200), point(150), point(80), point(220))
        val bad = initial.copy(manual = targets.copy(calories = point(2500)))
        assertThatThrownBy { command(bad) }.isInstanceOf(InvalidAssessment::class.java)
        val accepted = accept(command(initial.copy(manual = targets)))
        assertThat(accepted.path("goal").path("personalOnly").asBoolean()).isTrue()
        assertThat(accepted.path("goal").path("calories").path("center").asInt()).isEqualTo(2200)
        assertThat(plans()).isEmpty()
        val alternative = command(recalc.copy(individualApproach = true))
        failure("INVALID_REQUEST") { accept(alternative) }
        assertThat(events()).hasSize(1)
        val state = accept(alternative.copy(acceptWithoutNumbers = true))
        assertThat(state.path("goal").path("outcome").asString()).isEqualTo("NO_CALORIE_GOAL")
        assertThat(state.path("goal").has("calories")).isFalse()
        assertThat(state.path("nextStep").asString()).isEqualTo("DONE")
        assertThat(state.path("onboardingCompleted").asBoolean()).isTrue()
        assertThat(events()).hasSize(2)
        assertThat(plans()).isEmpty()
    }

    @Test
    fun waterVersionFencesParallelDevicesAndRecalculationPreservesSelection(): Unit = with(Account()) {
        accept()
        val old = command(recalc)
        val key = UUID.randomUUID()
        val choice = HealthWaterCommand(0, 1750)
        goals.water(user, key, choice)
        failure("NEEDS_NEW_PREVIEW") { accept(old) }
        failure("VERSION_CONFLICT") { goals.water(user, UUID.randomUUID(), HealthWaterCommand(0, 1850)) }
        val state = accept(command(recalc))
        assertThat(state.path("goal").path("revision").asLong()).isEqualTo(1)
        assertThat(state.path("latest").path("revision").asLong()).isEqualTo(2)
        assertThat(state.path("hydration").path("targetMl").asInt()).isEqualTo(1750)
        assertThat(state.path("hydrationRevision").asLong()).isEqualTo(1)
        assertThat(plans().getValue(day).getValue("revision").toString()).isEqualTo("1")
        assertThat(plans().getValue(day.plusDays(1)).getValue("revision").toString()).isEqualTo("2")
        val removed = goals.water(user, UUID.randomUUID(), HealthWaterCommand(1, null))
        assertThat(removed.path("hydration").isNull).isTrue()
        assertThat(goals.water(user, key, choice).path("hydration").path("targetMl").asInt()).isEqualTo(1750)
        assertThat(events()).hasSize(4)
    }

    @Test
    fun safeWeightChangeOffersRecalculationWithoutSuspendingThePlan(): Unit = with(Account()) {
        accept(command(initial.copy(measuredAt = now.minusSeconds(30 * 86400).atOffset(ZoneOffset.UTC))))
        store.addManual(user, UUID.randomUUID(), 80.toBigDecimal(), now.atOffset(ZoneOffset.UTC), 0)
        val state = state()
        assertThat(state.path("nextStep").asString()).isEqualTo("RECALCULATE")
        assertThat(state.path("goal").path("outcome").asString()).isEqualTo("CALCULATED")
        assertThat(plans()).hasSize(7)
        assertThat(events()).hasSize(1)
    }

    @Test
    fun legacyAccountBelowMinimumAgeCannotResumeOrStartPlanning(): Unit = with(Account()) {
        profile = profile.copy(birthDate = day.minusYears(14).plusDays(1), onboardingCompleted = true)
        failure("MINIMUM_AGE") { state() }
        failure("MINIMUM_AGE") { plans() }
        failure("MINIMUM_AGE") { command() }
    }

    @Test
    fun profileRecheckPausesBeforeServingPlannerAndDoesNotDuplicateEvents(): Unit = with(Account()) {
        accept()
        assertThat(plans()).hasSize(7)
        profile = profile.copy(profileVersion = 3)
        assertThat(plans()).hasSize(7)
        profile = profile.copy(profileVersion = 4, heightCm = 210.0)
        assertThat(plans()).isEmpty()
        assertThat(state().path("nextStep").asString()).isEqualTo("RECALCULATE")
        assertThat(events().last().path("nutritionGoalVersion").path("outcome").asString()).isEqualTo("PAUSED")
        assertThat(events()).hasSize(2)
    }

    @Test
    fun lateImportCannotBecomeCurrentAndCorrectionOfASuspectPointRequiresFreshConsent(): Unit = with(Account()) {
        accept()
        val imports = HealthImports(store, clock)
        val id = UUID.fromString(imports.register(user, UUID.randomUUID(), "HEALTH_CONNECT", "UTC").path("connectionId").asString())
        fun send(seq: Int, external: String, kg: Int, time: String) {
            val packet = mapper.readTree("""{"generation":1,"seq":$seq,"items":[
                {"op":"WEIGHT_UPSERT","externalId":"$external","valueKg":$kg,"measuredAt":"$time","measurementOffsetMinutes":0}
            ]}""")
            imports.applyBatch(user, id, UUID.randomUUID(), packet)
        }
        val beforeImport = command(recalc)
        send(1, "late", 84, "2026-11-17T10:00:00Z")
        failure("NEEDS_NEW_PREVIEW") { accept(beforeImport) }
        assertThat(rows().last().kg).isEqualByComparingTo("85")
        assertThat(plans()).hasSize(7)
        send(2, "recent", 8, "2026-11-18T11:30:00Z")
        assertThat(state().path("nextStep").asString()).isEqualTo("VERIFY")
        assertThat(plans()).isEmpty()
        send(3, "recent", 85, "2026-11-18T11:30:00Z")
        assertThat(state().path("nextStep").asString()).isEqualTo("RECALCULATE")
        assertThat(plans()).isEmpty()
    }

    @Test
    fun crossingAndRemovalNeverSilentlySwitchToMaintenance(): Unit = with(Account()) {
        accept(command(initial.copy(measuredAt = now.minusSeconds(7 * 86400).atOffset(ZoneOffset.UTC))))
        val weight = store.addManual(user, UUID.randomUUID(), "74.90".toBigDecimal(), now.atOffset(ZoneOffset.UTC), 0)
        val id = UUID.fromString(weight.path("measurementId").asString())
        assertThat(state().path("nextStep").asString()).isEqualTo("PAUSE")
        assertThat(plans()).isEmpty()
        store.confirm(user, id, 1, UUID.randomUUID(), false)
        val reached = state()
        assertThat(reached.path("nextStep").asString()).isEqualTo("MAINTENANCE")
        assertThat(reached.path("goal").path("outcome").asString()).isEqualTo("PAUSED")
        store.deleteManual(user, id, 2, UUID.randomUUID())
        assertThat(state().path("nextStep").asString()).isEqualTo("RECALCULATE")
        assertThat(plans()).isEmpty()
    }

    @Test
    fun deletionErasesHistoryProofReplayAndPendingReviews(): Unit = with(Account()) {
        val key = UUID.randomUUID()
        val command = command(initial.copy(waterMl = 1750))
        accept(command, key)
        val deletion = HealthDeletion(db, mapper)
        val envelope = mapper.writeValueAsBytes(mapOf(
            "event_id" to UUID.randomUUID(), "event_type" to HealthDeletion.TYPE, "event_version" to 1,
            "producer" to "identity", "aggregate_type" to "account", "aggregate_id" to user, "occurred_at" to now,
            "payload" to mapOf("accountId" to user, "deletionRequestId" to UUID.randomUUID(), "requestedAt" to now),
        ))
        repeat(2) { deletion.handle(HealthDeletion.SUBJECT, envelope) }
        for (table in listOf("goal_versions", "goal_reviews", "outbox_events", "command_receipts", "weight_measurements")) {
            assertThat(count(table)).isZero()
        }
        assertThat(count("account_tombstones")).isOne()
        failure("NOT_FOUND") { accept(command, key) }
        failure("NOT_FOUND") { goals.history(user, null, 5) }
        failure("NOT_FOUND") { state() }
        assertThatThrownBy { db.jdbc.update("DELETE FROM account_tombstones WHERE user_id=?", user) }
            .isInstanceOf(DataAccessException::class.java)
    }

    @Test
    fun tomorrowsMaintenanceDoesNotHideTodaysReachedLossGoal(): Unit = with(Account()) {
        val loss = initial.copy(currentWeightKg = 76.toBigDecimal())
        accept(command(loss))
        val maintenance = recalc.copy(targetWeightKg = null, weeklyChangeKg = 0.toBigDecimal())
        val pending = accept(command(maintenance))
        assertThat(pending.path("goal").path("revision").asLong()).isEqualTo(1)
        assertThat(pending.path("latest").path("revision").asLong()).isEqualTo(2)
        val crossing = store.addManual(user, UUID.randomUUID(), "74.90".toBigDecimal(), now.atOffset(ZoneOffset.UTC), 0)
        store.confirm(user, UUID.fromString(crossing.path("measurementId").asString()), 1, UUID.randomUUID(), false)
        assertThat(plans()).doesNotContainKey(day)
        assertThat(state().path("goal").path("outcome").asString()).isEqualTo("PAUSED")
    }
}
