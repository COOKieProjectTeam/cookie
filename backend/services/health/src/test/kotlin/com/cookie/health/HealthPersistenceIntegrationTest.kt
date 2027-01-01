package com.cookie.health

import com.cookie.contracts.assessment.AssessmentKeyUnavailable
import com.cookie.contracts.assessment.AssessmentWire
import com.cookie.health.config.HealthProperties
import com.cookie.health.messaging.HealthBroker
import com.cookie.health.messaging.HealthDeletion
import com.cookie.health.messaging.HealthPublisher
import com.cookie.health.messaging.InitialWeightConsumer
import com.cookie.health.messaging.InvalidHealthEvent
import com.cookie.health.persistence.HealthDatabase
import com.cookie.health.persistence.HealthImports
import com.cookie.health.persistence.HealthMeasurements
import com.cookie.health.security.AssessmentReceipts
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.SignedJWT
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.nats.client.JetStreamOptions
import io.nats.client.Nats
import io.nats.client.PullSubscribeOptions
import com.cookie.platform.messaging.DevelopmentJetStreamTopology
import org.testcontainers.images.builder.Transferable
import java.time.Duration
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.mock.env.MockEnvironment
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

@Tag("integration")
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HealthPersistenceIntegrationTest {
    private lateinit var owner: JdbcTemplate
    private lateinit var db: HealthDatabase
    private lateinit var measurements: HealthMeasurements
    private lateinit var imports: HealthImports
    private val mapper = JsonMapper.builder().findAndAddModules().build()
    private val instant = Instant.parse("2026-11-18T12:00:00Z")
    private val clock = Clock.fixed(instant, ZoneOffset.UTC)

    @BeforeAll
    fun init() {
        val admin = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
        owner = JdbcTemplate(admin)
        owner.execute("CREATE ROLE health_app LOGIN PASSWORD 'test-only-runtime'")
        Flyway.configure().dataSource(admin).load().migrate()
        val runtime = DriverManagerDataSource(postgres.jdbcUrl, "health_app", "test-only-runtime")
        db = HealthDatabase(JdbcTemplate(runtime), TransactionTemplate(DataSourceTransactionManager(runtime)))
        measurements = HealthMeasurements(db, mapper, clock)
        imports = HealthImports(measurements, clock)
    }

    @BeforeEach
    fun cleanup() {
        owner.execute("TRUNCATE account_tombstones,inbox_events,connections,command_receipts,outbox_events CASCADE")
    }

    @Test
    fun upgradeWaitsForOutstandingResultsAndPreservesFirstWeight() {
        owner.execute("CREATE DATABASE health_upgrade")
        val url = postgres.jdbcUrl.substringBeforeLast('/') + "/health_upgrade"
        val source = DriverManagerDataSource(url, postgres.username, postgres.password)
        val sql = JdbcTemplate(source)
        Flyway.configure().dataSource(source).target("4").load().migrate()
        val dbSource = DriverManagerDataSource(url, "health_app", "test-only-runtime")
        val probe = HealthDatabase(JdbcTemplate(dbSource), TransactionTemplate(DataSourceTransactionManager(dbSource)))
        assertThat(probe.ready()).isFalse()
        val account = UUID.randomUUID()
        val id = UUID.randomUUID()
        sql.update("""INSERT INTO weight_measurements(user_id,id,source,first_weight,version,value_kg,measured_at)
            VALUES (?,?,'MANUAL',true,1,71.25,now())""", account, id)
        sql.update("INSERT INTO assessment_executions VALUES (?,?,?,'fixture')", account, UUID.randomUUID(), UUID.randomUUID())
        sql.update("""INSERT INTO outbox_events(event_id,user_id,event_type,event_version,aggregate_type,
            aggregate_id,aggregate_version,payload) VALUES (?,?,'health.goal_assessment.resolved',1,'goal_attempt',?,1,'{}')""",
            UUID.randomUUID(), account, UUID.randomUUID().toString())
        val flyway = Flyway.configure().dataSource(source).load()
        assertThatThrownBy { flyway.migrate() }.hasStackTraceContaining("Drain the assessment result outbox")
        assertThat(sql.queryForObject("SELECT count(*) FROM assessment_executions", Int::class.java)).isEqualTo(1)
        sql.update("UPDATE outbox_events SET published_at=now()")
        flyway.migrate()
        sql.execute("SELECT health_apply_runtime_grants()")
        assertThat(probe.ready()).isTrue()
        val runtime = probe.jdbc
        assertThat(runtime.queryForObject("SELECT to_regclass('assessment_executions') IS NULL", Boolean::class.java)).isTrue()
        assertThat(runtime.queryForObject("SELECT id FROM weight_measurements WHERE first_weight AND value_kg=71.25",
            UUID::class.java)).isEqualTo(id)
        assertThatThrownBy { runtime.update("UPDATE weight_measurements SET first_weight=false") }
            .isInstanceOf(org.springframework.dao.DataAccessException::class.java)
    }

    @Test
    fun assessmentSizeBoundsSigningAndVerificationKeyIdsInUtf8(@TempDir dir: Path) {
        val env = MockEnvironment().apply { setActiveProfiles("test") }
        val file = dir.resolve("signing.json")
        val props = HealthProperties().apply { receiptKeyPath = file.toString() }
        val valid = "я".repeat(64)
        for (kid in listOf(valid, valid + "a", "x".repeat(5100), "key\n")) {
            val key = ECKeyGenerator(Curve.P_256).keyID(kid).generate()
            Files.writeString(file, key.toJSONString())
            if (kid == valid) assertThat(AssessmentReceipts(props, env, mapper).publicKey.keyID).isEqualTo(valid)
            else assertThatThrownBy { AssessmentReceipts(props, env, mapper) }.isInstanceOf(IllegalArgumentException::class.java)
            Files.writeString(file, JWKSet(key.toPublicJWK()).toString())
            if (kid == valid) assertThat(AssessmentWire.signingKeys(file.toString()).single().keyID).isEqualTo(valid)
            else assertThatThrownBy { AssessmentWire.signingKeys(file.toString()) }.isInstanceOf(AssessmentKeyUnavailable::class.java)
        }
    }

    @Test
    fun assessmentSizePreventsHandingOutAnUnusableSignedReceipt() {
        val env = MockEnvironment().apply { setActiveProfiles("test") }
        val signer = AssessmentReceipts(HealthProperties(), env, mapper)
        val input = read("""{"purpose":"INITIAL","profileVersion":1,"goalRevision":0,"timezone":"UTC",
            "currentWeightKg":71.25,"measuredAt":"2026-11-18T11:30:00Z","measurementOffsetMinutes":0}""")
        val result = read("""{"outcome":"NO_CALORIE_GOAL","reason":"OUTSIDE_POLICY_SCOPE",
            "waterMl":1500,"policyVersion":"test","assessmentDate":"2026-11-18"}""") as ObjectNode
        val user = UUID.randomUUID()
        fun issue() = signer.issue(user, input, result, "test", instant.atZone(ZoneOffset.UTC).toLocalDate(),
            instant, instant.plusSeconds(1800))
        // Every three extra ASCII bytes add four base64url characters to the compact receipt.
        result.put("extra", "")
        val padding = (8192 - issue().length) / 4 * 3
        result.put("extra", "a".repeat(padding))
        val nearLimit = issue()
        assertThat(nearLimit.length).isBetween(8189, 8192)
        val claims = AssessmentWire.claims(nearLimit, listOf(signer.publicKey), user, instant)
        assertThat(AssessmentWire.assessment(mapper, claims, input)).isEqualTo(result)
        result.put("extra", "a".repeat(padding + 3))
        assertThatThrownBy { issue() }.isInstanceOf(HealthFailure::class.java)
            .hasMessage("SERVICE_UNAVAILABLE").hasFieldOrPropertyWithValue("status", 503)
    }

    @Test
    fun delayedInitialWeightIsBoundToTheAcceptedPreviewAndRecordedOnce(@TempDir dir: Path) {
        val user = UUID.randomUUID()
        val env = MockEnvironment().apply { setActiveProfiles("test") }
        val props = HealthProperties()
        val signer = AssessmentReceipts(props, env, mapper)
        val privateKey = RSAKeyGenerator(2048).keyID("weight").generate()
        val keyFile = dir.resolve("keys.json")
        props.assessmentDecryptionKeys = keyFile.toString()
        val consumer = InitialWeightConsumer(measurements, signer, props, mapper, env)
        val issued = instant.minusSeconds(86400)
        val date = issued.atZone(ZoneOffset.UTC).toLocalDate()
        val input = read("""{"purpose":"INITIAL","profileVersion":1,"goalRevision":0,"timezone":"UTC",
            "currentWeightKg":71.25,"measuredAt":"2026-11-17T11:30:00Z","measurementOffsetMinutes":-720}""")
        val result = read("""{"outcome":"NO_CALORIE_GOAL","reason":"OUTSIDE_POLICY_SCOPE",
            "waterMl":1500,"policyVersion":"previous-policy","assessmentDate":"$date"}""")
        fun sign(data: JsonNode) = signer.issue(user, data, result, "previous-policy", date, issued, issued.plusSeconds(1800))
        val signed = sign(input)
        val accepted = issued.plusSeconds(60)
        val claims = AssessmentWire.claims(signed, listOf(signer.publicKey), user, accepted)
        assertThat(AssessmentWire.assessment(mapper, claims, input)).isEqualTo(result)
        fun message(
            id: UUID = UUID.randomUUID(), account: UUID = user, data: JsonNode = input, receipt: String = signed,
            receiptId: String = SignedJWT.parse(receipt).jwtClaimsSet.jwtid, at: Instant = accepted,
        ): ByteArray {
            val encrypted = AssessmentWire.encrypt(privateKey.toPublicJWK(), AssessmentWire.initialWeight(mapper, account, receipt, at, data))
            return mapper.writeValueAsBytes(mapOf(
                "event_id" to id, "producer" to "user", "occurred_at" to at, "event_version" to 1,
                "event_type" to AssessmentWire.INITIAL_WEIGHT, "aggregate_type" to "user", "aggregate_id" to account,
                "aggregate_version" to 5, "payload" to mapOf("accountId" to account, "receiptId" to receiptId,
                    "encryptedPayload" to encrypted),
            ))
        }
        fun handle(bytes: ByteArray) = consumer.handle(InitialWeightConsumer.SUBJECT, bytes)
        // A retained delivery committed under the previous durable must not require a retired key.
        db.transactions.executeWithoutResult { tx ->
            val previous = UUID.randomUUID()
            db.jdbc.update("INSERT INTO inbox_events(consumer_name,event_id,event_type) VALUES (?,?,?)",
                HealthDeletion.CONSUMER, previous, AssessmentWire.INITIAL_WEIGHT)
            handle(message(id = previous))
            assertThat(db.jdbc.queryForObject("SELECT count(event_id) FROM inbox_events", Int::class.java)).isOne()
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM weight_measurements", Int::class.java)).isZero()
            tx.setRollbackOnly()
        }
        val command = message()
        assertThatThrownBy { handle(command) }.isInstanceOf(AssessmentKeyUnavailable::class.java)
        Files.writeString(keyFile, JWKSet(privateKey).toString(false))
        val recalc = sign((input.deepCopy() as ObjectNode).put("purpose", "RECALC"))
        assertThat(SignedJWT.parse(recalc).jwtClaimsSet.getClaim("initialWeightHash")).isNull()
        for (invalid in listOf(
            message(account = UUID.randomUUID()), message(receiptId = UUID.randomUUID().toString()),
            message(data = (input.deepCopy() as ObjectNode).put("measurementOffsetMinutes", 0)),
            message(receipt = recalc), message(at = issued.plusSeconds(1800)),
        )) {
            assertThatThrownBy { handle(invalid) }.isInstanceOf(InvalidHealthEvent::class.java)
        }
        db.transactions.executeWithoutResult { transaction ->
            handle(command)
            transaction.setRollbackOnly()
        }
        for (table in listOf("inbox_events", "weight_measurements", "outbox_events")) {
            assertThat(owner.queryForObject("SELECT count(*) FROM $table", Int::class.java)).isZero()
        }
        // Same message and same command with a new envelope race before the first ACK.
        val deliveries = listOf(command, command, message()).map { CompletableFuture.runAsync { handle(it) } }
        deliveries.forEach { it.get(10, TimeUnit.SECONDS) }
        assertThat(owner.queryForObject("SELECT count(*) FROM inbox_events", Int::class.java)).isEqualTo(2)
        val weightId = requireNotNull(owner.queryForObject("""SELECT id FROM weight_measurements WHERE first_weight
            AND user_id=? AND value_kg=71.25 AND measurement_local_date='2026-11-16'""", UUID::class.java, user))
        assertThat(owner.queryForList("SELECT event_type FROM outbox_events", String::class.java))
            .containsExactly("health.weight.changed")
        measurements.deleteManual(user, weightId, 1, UUID.randomUUID())
        handle(message())
        assertThat(owner.queryForObject("SELECT deleted FROM weight_measurements", Boolean::class.java)).isTrue()
        assertThat(owner.queryForObject("SELECT count(*) FROM outbox_events", Int::class.java)).isEqualTo(2)
        val deletion = mapper.writeValueAsBytes(mapOf(
            "event_id" to UUID.randomUUID(), "event_type" to HealthDeletion.TYPE, "event_version" to 1,
            "producer" to "identity", "aggregate_type" to "account", "aggregate_id" to user, "occurred_at" to instant,
            "payload" to mapOf("accountId" to user, "deletionRequestId" to UUID.randomUUID(), "requestedAt" to instant),
        ))
        HealthDeletion(db, mapper).handle(HealthDeletion.SUBJECT, deletion)
        handle(message())
        assertThat(owner.queryForObject("SELECT count(*) FROM weight_measurements", Int::class.java)).isZero()
        assertThat(owner.queryForObject("SELECT count(*) FROM outbox_events", Int::class.java)).isZero()
    }

    @Test
    fun batchAtomicityAndFencing() {
        val user = UUID.randomUUID()
        val id = connection(user, "HEALTH_CONNECT")
        val key = UUID.randomUUID()
        val first = batch(1, 1, activity(6000), weight(72))
        val result = imports.applyBatch(user, id, key, first)
        assertThat(measurements.fingerprint(imports.applyBatch(user, id, key, first))).isEqualTo(measurements.fingerprint(result))
        assertThatThrownBy { imports.applyBatch(user, id, UUID.randomUUID(), first) }.hasMessage("IDEMPOTENCY_CONFLICT")

        val invalid = batch(1, 2, activity(7400), weight(-1))
        assertThatThrownBy { imports.applyBatch(user, id, UUID.randomUUID(), invalid) }.isInstanceOfSatisfying(HealthFailure::class.java) {
            assertThat(it.index).isEqualTo(1)
        }
        assertThat(owner.queryForObject("SELECT steps FROM activity_source_days", Int::class.java)).isEqualTo(6000)
        assertThat(owner.queryForObject("SELECT next_seq FROM connections", Long::class.java)).isEqualTo(2)
        val second = batch(1, 2, activity(7400), weight(71))
        val corrected = imports.applyBatch(user, id, UUID.randomUUID(), second)
        assertThat(corrected.path("items")[1].path("measurementId")).isEqualTo(result.path("items")[1].path("measurementId"))
        imports.applyBatch(user, id, UUID.randomUUID(), batch(1,3,activity(6100)))

        imports.applyBatch(user, id, key, first)
        assertThat(owner.queryForObject("SELECT steps FROM activity_source_days", Int::class.java)).isEqualTo(6100)
        assertThatThrownBy { imports.applyBatch(UUID.randomUUID(), id, key, first) }.hasMessage("NOT_FOUND")
        imports.changeConnection(user, id, 1, UUID.randomUUID(), resume = true)
        assertThatThrownBy { imports.applyBatch(user, id, key, first) }.hasMessage("STALE_GENERATION")
    }

    @Test
    fun appleReplacementDoesNotResurrectDeletedUuid() {
        val user = UUID.randomUUID()
        val id = connection(user, "APPLE_HEALTH")
        val oldUuid = "00000000-0000-4000-8000-000000000010"
        val newUuid = "00000000-0000-4000-8000-000000000011"
        val old = read("""{"op":"WEIGHT_UPSERT","externalId":"$oldUuid","valueKg":70,"measuredAt":"2026-11-18T11:30:00Z","measurementOffsetMinutes":0}""")
        val first = imports.applyBatch(user, id, UUID.randomUUID(), batch(1, 1, old))
        val deletion = read("""{"op":"WEIGHT_DELETE","externalId":"$oldUuid"}""")
        val replacement = read("""{"op":"WEIGHT_UPSERT","externalId":"$newUuid","valueKg":71,"measuredAt":"2026-11-18T11:30:00Z","measurementOffsetMinutes":0}""")
        val second = imports.applyBatch(user, id, UUID.randomUUID(), batch(1, 2, deletion, replacement))
        assertThat(second.path("items")[0].path("measurementId")).isEqualTo(first.path("items")[0].path("measurementId"))
        assertThat(second.path("items")[0].path("version").asLong()).isEqualTo(2)
        assertThat(second.path("items")[1].path("measurementId")).isNotEqualTo(first.path("items")[0].path("measurementId"))
        assertThat(imports.applyBatch(user, id, UUID.randomUUID(), batch(1, 3, old, deletion))
            .path("items").toList().map { it.path("status").asString() }).containsOnly("ALREADY_DELETED")
        val page = measurements.page(user,null,null,null,null,20)
        assertThat(page.path("items").size()).isEqualTo(1)
        assertThat(page.path("items")[0].path("measurementId")).isEqualTo(second.path("items")[1].path("measurementId"))
    }

    @Test
    fun initialWindowAllowsAnExplicitCorrectionOfAKnownOldMeasurement() {
        val user = UUID.randomUUID()
        val id = connection(user, "HEALTH_CONNECT")
        val historical = read(weight(71).toString().replace("2026-11-18","2026-09-18"))
        assertThatThrownBy { imports.applyBatch(user, id, UUID.randomUUID(), batch(1, 1, historical)) }
            .isInstanceOfSatisfying(HealthFailure::class.java) { assertThat(it.field).isEqualTo("measuredAt") }
        val first = imports.applyBatch(user, id, UUID.randomUUID(), batch(1, 1, weight(72)))
        val correction = imports.applyBatch(user, id, UUID.randomUUID(), batch(1, 2, historical))
        assertThat(correction.path("items")[0].path("measurementId")).isEqualTo(first.path("items")[0].path("measurementId"))
        assertThat(correction.path("items")[0].path("version").asLong()).isEqualTo(2)
    }

    @Test
    fun weightImportPersistsMeasurementDateAndRevisesOffsetAtSameInstant() {
        val user = UUID.randomUUID()
        val id = connection(user, "HEALTH_CONNECT")
        val original = weight(72, -720)
        val first = imports.applyBatch(user, id, UUID.randomUUID(), batch(1, 1, original)).path("items")[0]
        val stored = requireNotNull(measurements.byExternal(user, id, "hc-42"))
        assertThat(stored.measurementLocalDate.toString()).isEqualTo("2026-11-17")

        val corrected = weight(72, 840)
        val second = imports.applyBatch(user, id, UUID.randomUUID(), batch(1, 2, corrected)).path("items")[0]
        val revised = requireNotNull(measurements.byExternal(user, id, "hc-42"))
        assertThat(second.path("measurementId")).isEqualTo(first.path("measurementId"))
        assertThat(second.path("version").asLong()).isEqualTo(2)
        assertThat(revised.measuredAt?.toInstant()).isEqualTo(stored.measuredAt?.toInstant())
        assertThat(revised.measurementOffsetMinutes).isEqualTo(840)
        assertThat(revised.measurementLocalDate.toString()).isEqualTo("2026-11-19")
        val repeated = imports.applyBatch(user, id, UUID.randomUUID(), batch(1, 3, corrected)).path("items")[0]
        assertThat(repeated.path("status").asString()).isEqualTo("UNCHANGED")
        assertThat(repeated.path("version").asLong()).isEqualTo(2)
        assertThat(owner.queryForList(
            """SELECT payload->>'measurementLocalDate' FROM outbox_events
               WHERE user_id=? AND event_type='health.weight.changed' AND event_version=2 ORDER BY aggregate_version""",
            String::class.java, user,
        )).containsExactly("2026-11-17", "2026-11-19")
    }

    @Test
    fun weightImportRejectsMissingFractionalAndOutOfBoundsOffsets() {
        val user = UUID.randomUUID()
        val id = connection(user, "HEALTH_CONNECT")
        for (offset in listOf(null, "null", "1.5", "1081", "-1081", "4294967296")) {
            val item = weight(72) as ObjectNode
            if (offset == null) item.remove("measurementOffsetMinutes") else item.set("measurementOffsetMinutes", read(offset))
            assertThatThrownBy { imports.applyBatch(user, id, UUID.randomUUID(), batch(1, 1, item)) }
                .isInstanceOfSatisfying(HealthFailure::class.java) { assertThat(it.field).isEqualTo("measurementOffsetMinutes") }
        }
        val accepted = imports.applyBatch(user, id, UUID.randomUUID(), batch(1, 1, weight(72, 1080), weight(72, -1080)))
        assertThat(accepted.path("items").toList().map { it.path("status").asString() }).containsExactly("APPLIED", "APPLIED")
    }

    @Test
    fun connectionChangesPublishOnlyChangedActiveCounts() {
        val user = UUID.randomUUID()
        val id = connection(user, "HEALTH_CONNECT")
        val disconnect = UUID.randomUUID()
        imports.changeConnection(user, id, 1, disconnect, resume = false)
        imports.changeConnection(user, id, 1, disconnect, resume = false)
        imports.changeConnection(user, id, 2, UUID.randomUUID(), resume = false)
        imports.changeConnection(user, id, 2, UUID.randomUUID(), resume = true)
        val purge = UUID.randomUUID()
        imports.startPurge(user, id, purge, 3)
        imports.startPurge(user, id, purge, 3)
        val changes = owner.query(
            """SELECT aggregate_version,payload->>'activeConnectionCount' FROM outbox_events
               WHERE user_id=? AND event_type='health.connection_summary.changed' AND event_version=1 ORDER BY aggregate_version""",
            { row, _ -> row.getLong(1) to row.getLong(2) }, user,
        )
        assertThat(changes).containsExactly(1L to 1L, 2L to 0L, 3L to 1L, 4L to 0L)
    }

    @Test
    fun newestEffectiveRevisionSelectsUnassignedDaysAcrossDateLine() {
        val user = UUID.randomUUID()
        val east = "Pacific/Kiritimati"
        val west = "Pacific/Pago_Pago"
        fun at(instant: String) = HealthImports(measurements, Clock.fixed(Instant.parse(instant), ZoneOffset.UTC))
        val before = at("2026-12-07T09:00:00Z")
        fun register(timezone: String) = UUID.fromString(
            before.register(user, UUID.randomUUID(), "HEALTH_CONNECT", timezone).path("connectionId").asString(),
        )
        fun snapshot(day: String, zone: String, steps: Int) = read(
            """{"op":"ACTIVITY_SNAPSHOT","localDate":"$day","timezone":"$zone","steps":$steps,"activeKcal":null}""",
        )
        val first = register(east)
        val second = register(west)
        val third = register(west)
        val pinned = "2026-12-07"
        val unassigned = "2026-12-08"
        before.applyBatch(user, first, UUID.randomUUID(), batch(1, 1, snapshot(pinned, east, 10)))
        assertThat(before.setPrimary(user, UUID.randomUUID(), second, 1, west).path("effectiveFrom").asString())
            .isEqualTo(unassigned)
        val between = at("2026-12-07T10:30:00Z")
        assertThat(between.setPrimary(user, UUID.randomUUID(), third, 2, west).path("effectiveFrom").asString())
            .isEqualTo(pinned)

        val after = at("2026-12-08T11:30:00Z")
        after.applyBatch(user, third, UUID.randomUUID(), batch(1, 1, snapshot(unassigned, west, 30), snapshot(pinned, west, 31)))
        after.applyBatch(user, second, UUID.randomUUID(), batch(1, 1, snapshot(unassigned, west, 20)))
        after.applyBatch(user, first, UUID.randomUUID(), batch(1, 2, snapshot(pinned, east, 11)))
        fun publishedSteps(day: String, source: UUID) = owner.queryForList(
            """SELECT (payload->>'steps')::int FROM outbox_events WHERE user_id=? AND connection_id=?
                AND payload->>'localDate'=? ORDER BY aggregate_version""", Int::class.javaObjectType, user, source, day,
        )
        assertThat(publishedSteps(unassigned, third)).containsExactly(30)
        assertThat(publishedSteps(unassigned, second)).isEmpty()
        assertThat(publishedSteps(pinned, first)).containsExactly(10, 11)
        assertThat(publishedSteps(pinned, third)).isEmpty()
    }

    @Test
    fun cleanupRetainsEvidenceAndRejectsEarlyPrimaryChange() {
        val user = UUID.randomUUID()
        val old = connection(user, "APPLE_HEALTH")
        val next = connection(user, "HEALTH_CONNECT")
        imports.setPrimary(user, UUID.randomUUID(), next, 1, "Pacific/Kiritimati")
        val premature = read("""{"op":"ACTIVITY_SNAPSHOT","localDate":"2026-11-19","timezone":"Pacific/Kiritimati","steps":42,"activeKcal":null}""")
        assertThatThrownBy { imports.applyBatch(user, next, UUID.randomUUID(), batch(1, 1, premature)) }.hasMessage("INVALID_REQUEST")

        val key = UUID.randomUUID()
        val appleWeight = read("""{"op":"WEIGHT_UPSERT","externalId":"00000000-0000-4000-8000-000000000010","valueKg":70,"measuredAt":"2026-11-18T11:30:00Z","measurementOffsetMinutes":0}""")
        val immutablePacket = batch(1, 1, appleWeight)
        imports.applyBatch(user, old, key, immutablePacket)
        owner.update("UPDATE import_batches SET created_at=now()-interval '31 days'")
        imports.scrubImportMetadata()
        assertThat(owner.queryForObject("SELECT response IS NULL FROM import_batches", Boolean::class.java)).isTrue()
        assertThat(imports.applyBatch(user, old, key, immutablePacket).path("status").asString()).isEqualTo("ALREADY_APPLIED")
        assertThat(db.jdbc.update("DELETE FROM import_batches")).isZero()
        assertThat(db.jdbc.update("DELETE FROM primary_connection_periods")).isZero()
        assertThat(db.jdbc.update("DELETE FROM weight_measurements")).isZero()
        assertThat(db.jdbc.update("DELETE FROM connections")).isZero()
        assertThatThrownBy { db.jdbc.update("UPDATE connections SET timezone='Europe/Paris'") }.isInstanceOf(org.springframework.dao.DataAccessException::class.java)
        val purge = imports.startPurge(user, old, UUID.randomUUID(), 1)
        repeat(3) { imports.finishPurges() }
        assertThat(imports.purge(user, old, UUID.fromString(purge.path("purgeId").asString())).path("status").asString()).isEqualTo("COMPLETED")
        assertThat(owner.queryForObject("SELECT count(*) FROM weight_measurements", Int::class.java)).isZero()
        assertThat(owner.queryForObject("SELECT count(*) FROM outbox_events WHERE jsonb_exists(payload,'valueKg')", Int::class.java)).isZero()
    }

    @Test
    fun accountDeletionAndJetStreamOutbox() {
        val user = UUID.randomUUID()
        val other = UUID.randomUUID()
        val key = UUID.randomUUID()
        val measured = OffsetDateTime.parse("2026-11-18T11:00:00Z")
        val weight = measurements.addManual(user, key, 70.toBigDecimal(), measured, 0)
        assertThat(measurements.fingerprint(measurements.addManual(user, key, 70.toBigDecimal(), measured, 0))).isEqualTo(measurements.fingerprint(weight))
        val props = HealthProperties().apply { natsUrl = "nats://admin:fixture-only@${nats.host}:${nats.getMappedPort(4222)}" }
        val broker = HealthBroker(props, MockEnvironment().withProperty("spring.profiles.active", "test"))
        try {
            HealthPublisher(broker, db, props, SimpleMeterRegistry(), mapper).poll()
            val event = broker.connection().jetStreamManagement().getLastMessage(HealthBroker.STREAM, "cookie.events.health.weight.changed.v2")
            assertThat(mapper.readTree(event.data).path("payload").path("measurementId")).isEqualTo(weight.path("measurementId"))
        } finally { broker.close() }

        val deletion = mapper.writeValueAsBytes(mapOf(
            "event_id" to UUID.randomUUID(), "event_type" to HealthDeletion.TYPE, "event_version" to 1,
            "producer" to "identity", "aggregate_type" to "account", "aggregate_id" to user,
            "occurred_at" to instant, "payload" to mapOf("accountId" to user, "deletionRequestId" to UUID.randomUUID(), "requestedAt" to instant),
        ))
        val consumer = HealthDeletion(db, mapper)
        consumer.handle(HealthDeletion.SUBJECT, deletion)
        consumer.handle(HealthDeletion.SUBJECT, deletion)
        assertThat(owner.queryForObject("SELECT count(*) FROM inbox_events", Int::class.java)).isEqualTo(1)
        assertThat(owner.queryForObject("SELECT count(*) FROM outbox_events WHERE user_id=?", Int::class.java, user)).isZero()
        assertThatThrownBy { measurements.addManual(user, key, 70.toBigDecimal(), measured, 0) }.hasMessage("NOT_FOUND")
        assertThatThrownBy { db.jdbc.update("DELETE FROM account_tombstones") }.isInstanceOf(org.springframework.dao.DataAccessException::class.java)
        assertThat(measurements.addManual(other, key, 70.toBigDecimal(), measured, 0).path("source").asString()).isEqualTo("MANUAL")
    }

    @Test
    fun deletionSerializesWithWeightWritesInBothOrders() {
        for (deleteFirst in listOf(false,true)) {
            val user = UUID.randomUUID()
            val payload = mapper.writeValueAsBytes(mapOf(
                "event_id" to UUID.randomUUID(), "event_type" to HealthDeletion.TYPE, "event_version" to 1,
                "producer" to "identity", "aggregate_type" to "account", "aggregate_id" to user, "occurred_at" to instant,
                "payload" to mapOf("accountId" to user, "deletionRequestId" to UUID.randomUUID(), "requestedAt" to instant),
            ))
            val lifecycle = HealthDeletion(db,mapper)
            fun delete() = lifecycle.handle(HealthDeletion.SUBJECT,payload)
            fun write() { measurements.addManual(user,UUID.randomUUID(),70.toBigDecimal(),instant.minusSeconds(1).atOffset(ZoneOffset.UTC), 0) }

            val locked = CountDownLatch(1)
            val release = CountDownLatch(1)
            val winner = CompletableFuture.runAsync {
                db.transactions.executeWithoutResult {
                    db.lock(user)
                    locked.countDown()
                    check(release.await(5,TimeUnit.SECONDS))
                    if (deleteFirst) delete() else write()
                }
            }
            assertThat(locked.await(5,TimeUnit.SECONDS)).isTrue()
            val contender = CompletableFuture.supplyAsync { runCatching { if (deleteFirst) write() else delete() } }
            try {
                assertThatThrownBy { contender.get(200,TimeUnit.MILLISECONDS) }.isInstanceOf(TimeoutException::class.java)
            } finally { release.countDown() }
            winner.get(10,TimeUnit.SECONDS)
            val result = contender.get(10,TimeUnit.SECONDS)
            if (deleteFirst) assertThat(result.exceptionOrNull()).hasMessage("NOT_FOUND")
            else assertThat(result.isSuccess).isTrue()
            assertThat(owner.queryForObject("SELECT count(*) FROM weight_measurements WHERE user_id=?",Int::class.java,user)).isZero()
            assertThat(owner.queryForObject("SELECT count(*) FROM outbox_events WHERE user_id=?",Int::class.java,user)).isZero()
            assertThat(db.deleted(user)).isTrue()
        }
    }

    @Test
    fun restrictedBrokerRoleCanBindAndPublishOwnedSubjectsOnly() {
        val host = "${nats.host}:${nats.getMappedPort(4222)}"
        // Upgrade a local broker with the original combined filter in place.
        Nats.connect("nats://admin:fixture-only@$host").use { admin ->
            DevelopmentJetStreamTopology.ensure(admin, HealthBroker.STREAM, HealthDeletion.CONSUMER,
                listOf(HealthDeletion.SUBJECT, HealthDeletion.ACTIVATION, InitialWeightConsumer.SUBJECT))
        }
        val env = MockEnvironment().apply { setActiveProfiles("test") }
        val local = HealthBroker(HealthProperties().apply { natsUrl = "nats://admin:fixture-only@$host" }, env)
        try { local.connection() } finally { local.close() }
        val properties = HealthProperties().apply {
            natsUrl = "nats://health:fixture-only@$host"
            provisionLocalBroker = false
        }
        val broker = HealthBroker(properties, env)
        try {
            val connection = broker.connection()
            val options = JetStreamOptions.builder().requestTimeout(Duration.ofSeconds(2)).build()
            val admin = connection.jetStreamManagement(options)
            assertThat(admin.getConsumerInfo(HealthBroker.STREAM, HealthDeletion.CONSUMER).consumerConfiguration.filterSubjects)
                .containsExactlyInAnyOrder(HealthDeletion.SUBJECT, HealthDeletion.ACTIVATION, "cookie.events.user.profile.updated.v1")
            assertThat(admin.getConsumerInfo(HealthBroker.STREAM, InitialWeightConsumer.CONSUMER).consumerConfiguration.filterSubjects)
                .containsExactly(InitialWeightConsumer.SUBJECT)
            val js = connection.jetStream(options)
            val account = UUID.randomUUID()
            val deletion = mapper.writeValueAsBytes(mapOf(
                "event_id" to UUID.randomUUID(), "event_type" to HealthDeletion.TYPE, "event_version" to 1,
                "producer" to "identity", "aggregate_type" to "account", "aggregate_id" to account, "occurred_at" to instant,
                "payload" to mapOf("accountId" to account, "deletionRequestId" to UUID.randomUUID(), "requestedAt" to instant),
            ))
            Nats.connect("nats://admin:fixture-only@$host").use { publisher ->
                publisher.jetStream().publish(HealthDeletion.SUBJECT, deletion)
            }
            val durable = js.subscribe(null, PullSubscribeOptions.bind(HealthBroker.STREAM, HealthDeletion.CONSUMER))
            val first = durable.fetch(1, Duration.ofSeconds(5)).single()
            val handler = HealthDeletion(db, mapper)
            handler.handle(first.subject, first.data)
            // The first delivery committed without an ACK. Request redelivery and ACK only after processing it again.
            first.nak()
            val duplicate = durable.fetch(1, Duration.ofSeconds(5)).single()
            handler.handle(duplicate.subject, duplicate.data)
            duplicate.ackSync(Duration.ofSeconds(3))
            assertThat(owner.queryForObject("SELECT count(*) FROM inbox_events", Int::class.java)).isEqualTo(1)
            assertThat(db.deleted(account)).isTrue()
            assertThat(js.publish("cookie.events.health.goal.changed.v1", "{}".toByteArray()).seqno).isPositive()
            assertThat(js.publish("cookie.events.health.weight.changed.v2", "{}".toByteArray()).seqno).isPositive()
            assertThat(js.publish("cookie.events.health.connection_summary.changed.v1", "{}".toByteArray()).seqno).isPositive()
            assertThatThrownBy { js.publish("cookie.events.account.activated.v1", "{}".toByteArray()) }
                .isInstanceOf(Exception::class.java)
            assertThatThrownBy { js.publish(InitialWeightConsumer.SUBJECT, "{}".toByteArray()) }
                .isInstanceOf(Exception::class.java)
            assertThatThrownBy { admin.getLastMessage(HealthBroker.STREAM, "cookie.events.health.weight.changed.v2") }
                .isInstanceOf(Exception::class.java)
        } finally { broker.close() }
    }

    private fun connection(user: UUID, platform: String) = UUID.fromString(
        imports.register(user, UUID.randomUUID(), platform, "UTC").path("connectionId").asString(),
    )

    private fun batch(generation: Int, sequence: Int, vararg items: JsonNode): JsonNode =
        mapper.valueToTree(mapOf("generation" to generation, "seq" to sequence, "items" to items))
    private fun activity(steps: Int) = read("""{"op":"ACTIVITY_SNAPSHOT","localDate":"2026-11-18","timezone":"UTC","steps":$steps,"activeKcal":null}""")
    private fun weight(kg: Int, offset: Int = 0) = read("""{"op":"WEIGHT_UPSERT","externalId":"hc-42","valueKg":$kg,"measuredAt":"2026-11-18T11:30:00Z","measurementOffsetMinutes":$offset}""")
    private fun read(value: String): JsonNode = mapper.readTree(value)

    companion object {
        @Container @JvmStatic val postgres = PostgreSQLContainer("postgres:18.6-alpine3.24")
        private val brokerConfig = """
            jetstream {}
            authorization {
              users = [
                {user: admin, password: fixture-only},
                {user: health, password: fixture-only, permissions: ${Files.readString(
                    Path.of(requireNotNull(System.getProperty("cookie.test.broker-config")), "health-nats-permissions.json")
                )}}
              ]
            }
        """.trimIndent()
        @Container @JvmStatic val nats = GenericContainer("nats:2.12-alpine").withExposedPorts(4222)
            .withCopyToContainer(Transferable.of(brokerConfig), "/etc/nats/test.conf").withCommand("-c", "/etc/nats/test.conf")
    }
}
