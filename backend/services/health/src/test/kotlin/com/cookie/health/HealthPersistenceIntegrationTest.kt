package com.cookie.health

import com.cookie.health.config.HealthProperties
import com.cookie.health.messaging.HealthBroker
import com.cookie.health.messaging.HealthDeletion
import com.cookie.health.messaging.HealthPublisher
import com.cookie.health.persistence.HealthDatabase
import com.cookie.health.persistence.HealthImports
import com.cookie.health.persistence.HealthMeasurements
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
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal val healthBrokerUser = """
    {user: health, password: fixture-only, permissions: {
      publish: {allow: [
        "cookie.events.health.weight.changed.v2",
        "cookie.events.health.connection_summary.changed.v1",
        "cookie.events.health.activity.changed.v2",
        "cookie.events.health.goal_assessment.resolved.v1",
        "${'$'}JS.API.CONSUMER.INFO.COOKIE_EVENTS.health-lifecycle-v1",
        "${'$'}JS.API.CONSUMER.MSG.NEXT.COOKIE_EVENTS.health-lifecycle-v1",
        "${'$'}JS.ACK.COOKIE_EVENTS.health-lifecycle-v1.>"
      ]},
      subscribe: {allow: ["_INBOX.cookie.health.>"]}
    }}
""".trimIndent()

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
        owner.execute("TRUNCATE account_tombstones,inbox_events,connections,connection_summaries,command_receipts,outbox_events,assessment_executions CASCADE")
    }

    @Test
    fun readinessRequiresCurrentSchemaAndUpgradePreservesLegacyWeight() {
        owner.execute("CREATE DATABASE health_upgrade")
        val url = postgres.jdbcUrl.substringBeforeLast('/') + "/health_upgrade"
        val admin = DriverManagerDataSource(url, postgres.username, postgres.password)
        val runtime = DriverManagerDataSource(url, "health_app", "test-only-runtime")
        val upgrading = HealthDatabase(JdbcTemplate(runtime), TransactionTemplate(DataSourceTransactionManager(runtime)))
        Flyway.configure().dataSource(admin).target("3").load().migrate()
        val user = UUID.randomUUID()
        upgrading.jdbc.update("""INSERT INTO weight_measurements(user_id,id,source,version,value_kg,measured_at)
            VALUES (?,?,'MANUAL',1,72,now())""", user, UUID.randomUUID())
        assertThat(runCatching { upgrading.ready() }.getOrDefault(false)).isFalse()
        Flyway.configure().dataSource(admin).target("4").load().migrate()
        assertThat(runCatching { upgrading.ready() }.getOrDefault(false)).isFalse()
        Flyway.configure().dataSource(admin).load().migrate()
        assertThat(upgrading.ready()).isTrue()
        val page = HealthMeasurements(upgrading, mapper, clock).page(user, null, null, null, null, 20)
        assertThat(page.path("items")[0].path("measurementLocalDate").isNull).isTrue()
        assertThatThrownBy { upgrading.jdbc.update("DELETE FROM flyway_schema_history") }
            .isInstanceOf(org.springframework.dao.DataAccessException::class.java)
    }

    @Test
    fun malformedExternalIdsCannotDeleteAnExistingStringId() {
        val user = UUID.randomUUID()
        val id = connection(user, "HEALTH_CONNECT")
        imports.applyBatch(user, id, UUID.randomUUID(), batch(1, 1, (weight(70) as ObjectNode).put("externalId", "42")))
        for (invalid in listOf("""{"op":"WEIGHT_DELETE","externalId":42}""",
            """{"op":"WEIGHT_DELETE","externalId":null}""", """{"op":"WEIGHT_DELETE"}""")) {
            assertThatThrownBy { imports.applyBatch(user, id, UUID.randomUUID(), batch(1, 2, activity(0), read(invalid))) }
                .isInstanceOfSatisfying(HealthFailure::class.java) {
                    assertThat(it.field).isEqualTo("externalId")
                    assertThat(it.index).isEqualTo(1)
                }
        }
        assertThat(measurements.byExternal(user, id, "42")!!.deleted).isFalse()
        assertThat(owner.queryForObject("SELECT count(*) FROM activity_source_days", Int::class.java)).isZero()
    }

    @Test
    fun interruptedPublisherDoesNotClaimMoreRows() {
        connection(UUID.randomUUID(), "HEALTH_CONNECT")
        val properties = HealthProperties().apply { natsUrl = "nats://admin:fixture-only@${nats.host}:${nats.getMappedPort(4222)}" }
        val broker = HealthBroker(properties, MockEnvironment().withProperty("spring.profiles.active", "test"))
        try {
            val publisher = HealthPublisher(broker, db, properties, SimpleMeterRegistry(), mapper)
            val task = java.util.concurrent.FutureTask {
                Thread.currentThread().interrupt()
                publisher.poll()
                Thread.currentThread().isInterrupted
            }
            Thread(task).start()
            assertThat(task.get(10, TimeUnit.SECONDS)).isTrue()
            assertThat(owner.queryForObject("SELECT attempt_count FROM outbox_events", Int::class.java)).isZero()
        } finally { broker.close() }
    }

    @Test
    fun malformedAccountCannotEraseAValidAccount() {
        val user = UUID.fromString("019ac52e-ea44-71fb-8bbf-96726be82d44")
        connection(user, "HEALTH_CONNECT")
        val deletion = mapper.writeValueAsBytes(mapOf(
            "event_id" to UUID.randomUUID(), "event_type" to HealthDeletion.TYPE, "event_version" to 1,
            "producer" to "identity", "aggregate_type" to "account", "aggregate_id" to user,
            "occurred_at" to instant, "payload" to mapOf("accountId" to user.toString().drop(1),
                "deletionRequestId" to UUID.randomUUID(), "requestedAt" to instant),
        ))
        assertThatThrownBy { HealthDeletion(db, mapper).handle(HealthDeletion.SUBJECT, deletion) }
            .hasMessage("invalid_deletion_envelope")
        assertThat(owner.queryForObject("SELECT count(*) FROM inbox_events", Int::class.java)).isZero()
        assertThat(imports.list(user).path("items").size()).isEqualTo(1)
    }

    @Test
    fun invalidEventVersionCannotActivateOrDeleteAnAccount() {
        val user = UUID.randomUUID()
        val handler = HealthDeletion(db, mapper)
        val version = "18446744073709551617"
        fun message(type: String, payload: String) = """{"event_id":"${UUID.randomUUID()}","event_type":"$type",
            "event_version":$version,"producer":"identity","aggregate_type":"account","aggregate_id":"$user",
            "occurred_at":"$instant","payload":$payload}""".toByteArray()
        val delete = message(HealthDeletion.TYPE, """{"accountId":"$user","deletionRequestId":"${UUID.randomUUID()}","requestedAt":"$instant"}""")
        assertThatThrownBy { handler.handle(HealthDeletion.SUBJECT, delete) }.hasMessage("invalid_deletion_envelope")
        assertThatThrownBy { handler.activate(message("account.activated", """{"userId":"$user"}"""), measurements) }
            .hasMessage("invalid_activation_envelope")
        assertThat(db.deleted(user)).isFalse()
    }

    @Test
    fun importDisconnectResumeAndPurgeShareTheAccountFence() {
        val user = UUID.randomUUID()
        val id = connection(user, "HEALTH_CONNECT")
        val key = UUID.randomUUID()
        val original = batch(1, 1, weight(72), activity(0))
        val tasks = mutableListOf<CompletableFuture<Result<JsonNode>>>()
        val workers = java.util.concurrent.Executor { Thread.startVirtualThread(it) }
        val started = CountDownLatch(3)
        db.transactions.executeWithoutResult {
            db.lock(user)
            for (action in listOf<() -> JsonNode>(
                { imports.changeConnection(user, id, 1, UUID.randomUUID(), resume = false) },
                { imports.changeConnection(user, id, 1, UUID.randomUUID(), resume = true) },
                { imports.startPurge(user, id, UUID.randomUUID(), 1) },
            )) {
                tasks += CompletableFuture.supplyAsync({
                    started.countDown()
                    runCatching(action)
                }, workers)
            }
            check(started.await(5, TimeUnit.SECONDS))
            imports.applyBatch(user, id, key, original)
            assertThatThrownBy { tasks.first().get(150, TimeUnit.MILLISECONDS) }.isInstanceOf(TimeoutException::class.java)
            assertThat(tasks.none { it.isDone }).isTrue()
        }
        val results = tasks.map { it.get(10, TimeUnit.SECONDS) }
        assertThat(results.count { it.isSuccess }).isEqualTo(1)
        for (error in results.mapNotNull { it.exceptionOrNull() }) {
            assertThat(error).isInstanceOf(HealthFailure::class.java)
            assertThat(error.message).isIn("VERSION_CONFLICT", "NOT_FOUND")
        }
        assertThatThrownBy { imports.applyBatch(user, id, key, original) }.hasMessage("STALE_GENERATION")
        val purge = results.last().getOrElse { imports.startPurge(user, id, UUID.randomUUID(), 2) }
        val job = UUID.fromString(purge.path("purgeId").asString())
        assertThatThrownBy { imports.purge(UUID.randomUUID(), id, job) }.hasMessage("NOT_FOUND")
        repeat(4) { imports.finishPurges() }
        assertThat(imports.purge(user, id, job).path("status").asString()).isEqualTo("COMPLETED")
        assertThatThrownBy { imports.applyBatch(user, id, key, original) }.hasMessage("STALE_GENERATION")
        assertThat(owner.queryForList("SELECT event_type FROM outbox_events WHERE connection_id=? AND payload->>'deleted'='true'",
            String::class.java, id)).containsExactlyInAnyOrder("health.weight.changed", "health.activity.changed")
    }

    @Test
    fun scopedManualCorrectionsAndReplayDoNotRecreateDeletedData() {
        val user = UUID.randomUUID()
        val other = UUID.randomUUID()
        val time = instant.minusSeconds(1).atOffset(ZoneOffset.UTC)
        val key = UUID.randomUUID()
        val first = measurements.addManual(user, key, 72.toBigDecimal(), time, -720)
        val id = UUID.fromString(first.path("measurementId").asString())
        assertThat(measurements.page(other, null, null, null, null, 10).path("items").size()).isZero()
        assertThatThrownBy { measurements.deleteManual(other, id, 1, UUID.randomUUID()) }.hasMessage("NOT_FOUND")
        val update = UUID.randomUUID()
        fun correct() = measurements.editManual(user, id, 1, update, null, null, 840)
        assertThat(correct().path("measurementLocalDate").asString()).isEqualTo("2026-11-19")
        assertThat(correct().path("version").asLong()).isEqualTo(2)
        assertThatThrownBy { measurements.deleteManual(user, id, 1, UUID.randomUUID()) }.hasMessage("VERSION_CONFLICT")
        measurements.deleteManual(user, id, 2, UUID.randomUUID())
        assertThat(measurements.addManual(user, key, 72.toBigDecimal(), time, -720).path("measurementId"))
            .isEqualTo(first.path("measurementId"))
        assertThat(measurements.page(user, null, null, null, null, 20).path("items").size()).isZero()
        assertThat(owner.queryForList("SELECT aggregate_version FROM outbox_events ORDER BY aggregate_version", Long::class.javaObjectType))
            .containsExactly(1L, 2L, 3L)
    }

    @Test
    fun purgeWorkerRechecksDeferralAfterWaitingForAccountLock() {
        val user = UUID.randomUUID()
        val id = connection(user, "HEALTH_CONNECT")
        imports.startPurge(user, id, UUID.randomUUID(), 1)
        val worker = db.transactions.execute {
            db.lock(user)
            val task = CompletableFuture.runAsync { imports.finishPurges() }
            org.awaitility.Awaitility.await().pollInSameThread().atMost(Duration.ofSeconds(10)).until {
                db.jdbc.queryForObject("""SELECT EXISTS (SELECT FROM pg_locks
                    WHERE locktype='advisory' AND NOT granted AND pg_backend_pid()=ANY(pg_blocking_pids(pid)))""", Boolean::class.java) == true
            }
            db.jdbc.update("UPDATE purge_jobs SET retry_at=now()+interval '1 hour' WHERE user_id=?", user)
            task
        }
        requireNotNull(worker).get(10, TimeUnit.SECONDS)
        assertThat(owner.queryForObject("SELECT completed FROM purge_jobs WHERE user_id=?", Boolean::class.java, user)).isFalse()
    }

    @Test
    fun purgeUsesBoundedTransactionsEvenForTerminalWeightsAndReceipts() {
        val user = UUID.randomUUID()
        val id = connection(user, "HEALTH_CONNECT")
        owner.update("""INSERT INTO weight_measurements(user_id,id,source,connection_id,external_id,version,deleted)
            SELECT ?,gen_random_uuid(),'HEALTH_CONNECT',?,n::text,1,true FROM generate_series(1,501) n""", user, id)
        owner.update("""INSERT INTO import_batches(user_id,connection_id,generation,seq,idempotency_key,fingerprint)
            SELECT ?,?,1,n,gen_random_uuid(),'fixture' FROM generate_series(1,501) n""", user, id)
        imports.startPurge(user, id, UUID.randomUUID(), 1)
        imports.finishPurges()
        assertThat(owner.queryForObject("SELECT count(*) FROM weight_measurements", Int::class.java)).isEqualTo(1)
        assertThat(owner.queryForObject("SELECT completed FROM purge_jobs", Boolean::class.java)).isFalse()
        imports.finishPurges()
        assertThat(owner.queryForObject("SELECT count(*) FROM import_batches", Int::class.java)).isEqualTo(1)
        assertThat(owner.queryForObject("SELECT completed FROM purge_jobs", Boolean::class.java)).isFalse()
        imports.finishPurges()
        assertThat(owner.queryForObject("SELECT count(*) FROM import_batches", Int::class.java)).isZero()
        assertThat(owner.queryForObject("SELECT completed FROM purge_jobs", Boolean::class.java)).isTrue()
    }

    @Test
    fun ifMatchMustBePositiveEvenForAlreadyPurgingConnections() {
        val user = UUID.randomUUID()
        val id = connection(user, "HEALTH_CONNECT")
        imports.startPurge(user, id, UUID.randomUUID(), 1)
        assertThatThrownBy { imports.startPurge(user, id, UUID.randomUUID(), 0) }.hasMessage("INVALID_REQUEST")
    }

    @Test
    fun upgradedWriterCanReplayACommittedLegacyDecimalButNewKeysStayExact() {
        val user = UUID.randomUUID()
        val id = connection(user, "HEALTH_CONNECT")
        val legacyKey = UUID.randomUUID()
        val packet = batch(1, 1, weight(72)).toString().replace("\"valueKg\":72", "\"valueKg\":72.000000000000001")
        val legacy = read(packet)
        imports.applyBatch(user, id, legacyKey, legacy)
        owner.update("UPDATE import_batches SET fingerprint=?", measurements.fingerprint(legacy))
        val exactMapper = mapper.rebuild().enable(tools.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build()
        val strict = HealthImports(HealthMeasurements(db, exactMapper, clock), clock)
        val original = exactMapper.readTree(packet)
        assertThat(measurements.fingerprint(legacy)).isNotEqualTo(measurements.fingerprint(original))
        assertThat(strict.applyBatch(user, id, legacyKey, original).path("status").asString()).isEqualTo("COMMITTED")
        owner.update("UPDATE import_batches SET created_at=now()-interval '31 days'")
        strict.scrubImportMetadata()
        assertThat(strict.applyBatch(user, id, legacyKey, original).path("status").asString()).isEqualTo("ALREADY_APPLIED")
        val key = UUID.randomUUID()
        strict.applyBatch(user, id, key, batch(1, 2, weight(72)))
        assertThatThrownBy { strict.applyBatch(user, id, key, (original as ObjectNode).put("seq", 2)) }
            .hasMessage("IDEMPOTENCY_CONFLICT")
        assertThat(owner.queryForObject("SELECT count(*) FROM weight_measurements", Int::class.java)).isEqualTo(1)
    }

    @Test
    fun batchAtomicityAndFencing() {
        val user = UUID.randomUUID()
        val id = connection(user, "HEALTH_CONNECT")
        val key = UUID.randomUUID()
        val first = batch(1, 1, activity(6000), weight(72))
        assertThatThrownBy { imports.applyBatch(user, id, key, batch(1, 2, weight(73))) }
            .isInstanceOfSatisfying(HealthFailure::class.java) {
                assertThat(it.code).isEqualTo("SEQUENCE_GAP")
                assertThat(it.expectedSequence).isEqualTo(1)
            }
        val result = imports.applyBatch(user, id, key, first)
        assertThatThrownBy { imports.applyBatch(user, id, key, batch(1, 1, activity(0), weight(72))) }
            .hasMessage("IDEMPOTENCY_CONFLICT")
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
        // The new calendar is still on Dec 6. The pinned source can correct Dec 7.
        between.applyBatch(user, first, UUID.randomUUID(), batch(1, 2, snapshot(pinned, east, 11)))
        assertThat(between.setPrimary(user, UUID.randomUUID(), third, 2, west).path("effectiveFrom").asString())
            .isEqualTo(pinned)

        val after = at("2026-12-08T11:30:00Z")
        after.applyBatch(user, third, UUID.randomUUID(), batch(1, 1, snapshot(unassigned, west, 30), snapshot(pinned, west, 31)))
        after.applyBatch(user, second, UUID.randomUUID(), batch(1, 1, snapshot(unassigned, west, 20)))
        after.applyBatch(user, first, UUID.randomUUID(), batch(1, 3, snapshot(pinned, east, 12)))
        fun publishedSteps(day: String, source: UUID) = owner.queryForList(
            """SELECT (payload->>'steps')::int FROM outbox_events WHERE user_id=? AND connection_id=?
                AND payload->>'localDate'=? ORDER BY aggregate_version""", Int::class.javaObjectType, user, source, day,
        )
        assertThat(publishedSteps(unassigned, third)).containsExactly(30)
        assertThat(publishedSteps(unassigned, second)).isEmpty()
        assertThat(publishedSteps(pinned, first)).containsExactly(10, 11, 12)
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
        val correlation = UUID.randomUUID().toString()
        val weight = org.slf4j.MDC.putCloseable(com.cookie.platform.web.RequestIdFilter.REQUEST_ID_MDC, correlation).use {
            measurements.addManual(user, key, 70.toBigDecimal(), measured, 0)
        }
        assertThat(measurements.fingerprint(measurements.addManual(user, key, 70.toBigDecimal(), measured, 0))).isEqualTo(measurements.fingerprint(weight))
        val props = HealthProperties().apply { natsUrl = "nats://admin:fixture-only@${nats.host}:${nats.getMappedPort(4222)}" }
        val broker = HealthBroker(props, MockEnvironment().withProperty("spring.profiles.active", "test"))
        try {
            HealthPublisher(broker, db, props, SimpleMeterRegistry(), mapper).poll()
            val event = broker.connection().jetStreamManagement().getLastMessage(HealthBroker.STREAM, "cookie.events.health.weight.changed.v2")
            assertThat(mapper.readTree(event.data).path("payload").path("measurementId")).isEqualTo(weight.path("measurementId"))
            assertThat(mapper.readTree(event.data).path("correlation_id").asString()).isEqualTo(correlation)
        } finally { broker.close() }

        val deletion = mapper.writeValueAsBytes(mapOf(
            "event_id" to UUID.randomUUID(), "event_type" to HealthDeletion.TYPE, "event_version" to 1,
            "producer" to "identity", "aggregate_type" to "account", "aggregate_id" to user,
            "occurred_at" to instant, "payload" to mapOf("accountId" to user, "deletionRequestId" to UUID.randomUUID(), "requestedAt" to instant),
        ))
        val registry = SimpleMeterRegistry()
        val consumer = HealthDeletion(HealthDatabase(db.jdbc, db.transactions, registry), mapper)
        consumer.handle(HealthDeletion.SUBJECT, deletion)
        consumer.handle(HealthDeletion.SUBJECT, deletion)
        assertThat(registry.get("cookie.health.inbox.duplicates").counter().count()).isEqualTo(1.0)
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
        Nats.connect("nats://admin:fixture-only@$host").use { admin ->
            DevelopmentJetStreamTopology.ensure(admin, HealthBroker.STREAM, HealthDeletion.CONSUMER,
                listOf(HealthDeletion.SUBJECT, HealthDeletion.ACTIVATION, "cookie.events.user.goal_assessment.requested.v1"))
        }
        val properties = HealthProperties().apply {
            natsUrl = "nats://health:fixture-only@$host"
            provisionLocalBroker = false
        }
        val broker = HealthBroker(properties, MockEnvironment().withProperty("spring.profiles.active", "test"))
        try {
            val connection = broker.connection()
            val options = JetStreamOptions.builder().requestTimeout(Duration.ofSeconds(2)).build()
            val admin = connection.jetStreamManagement(options)
            assertThat(admin.getConsumerInfo(HealthBroker.STREAM, HealthDeletion.CONSUMER).name).isEqualTo(HealthDeletion.CONSUMER)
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
            assertThat(js.publish("cookie.events.health.weight.changed.v2", "{}".toByteArray()).seqno).isPositive()
            assertThat(js.publish("cookie.events.health.connection_summary.changed.v1", "{}".toByteArray()).seqno).isPositive()
            assertThatThrownBy { js.publish("cookie.events.account.activated.v1", "{}".toByteArray()) }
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
                $healthBrokerUser
              ]
            }
        """.trimIndent()
        @Container @JvmStatic val nats = GenericContainer("nats:2.12-alpine").withExposedPorts(4222)
            .withCopyToContainer(Transferable.of(brokerConfig), "/etc/nats/test.conf").withCommand("-c", "/etc/nats/test.conf")
    }
}
