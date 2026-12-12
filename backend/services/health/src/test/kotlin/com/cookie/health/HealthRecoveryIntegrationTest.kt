package com.cookie.health

import com.cookie.health.config.HealthProperties
import com.cookie.health.messaging.HealthAssessmentExecution
import com.cookie.health.messaging.HealthBroker
import com.cookie.health.messaging.HealthConsumer
import com.cookie.health.messaging.HealthDeletion
import com.cookie.health.messaging.HealthPublisher
import com.cookie.health.persistence.HealthDatabase
import com.cookie.health.persistence.HealthImports
import com.cookie.health.persistence.HealthMeasurements
import com.cookie.health.security.AssessmentReceipts
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.mock.env.MockEnvironment
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionTimedOutException
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.json.JsonMapper
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.HexFormat
import java.util.UUID

@Tag("integration")
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HealthRecoveryIntegrationTest {
    private val mapper = JsonMapper.builder().findAndAddModules().build()
    private val clock = Clock.fixed(Instant.parse("2026-11-18T12:00:00Z"), ZoneOffset.UTC)
    private val env = MockEnvironment().apply { setActiveProfiles("test") }
    private val properties = HealthProperties()
    private lateinit var owner: JdbcTemplate
    private lateinit var db: HealthDatabase
    private lateinit var measurements: HealthMeasurements
    private lateinit var broker: HealthBroker

    @BeforeAll
    fun setup() {
        val admin = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
        owner = JdbcTemplate(admin)
        owner.execute("CREATE ROLE health_app LOGIN PASSWORD 'runtime-test-only'")
        Flyway.configure().dataSource(admin).load().migrate()
        val runtime = DriverManagerDataSource(postgres.jdbcUrl, "health_app", "runtime-test-only")
        db = HealthDatabase(JdbcTemplate(runtime), TransactionTemplate(DataSourceTransactionManager(runtime)))
        measurements = HealthMeasurements(db, mapper, clock)
        properties.natsUrl = "nats://${nats.host}:${nats.getMappedPort(4222)}"
        broker = HealthBroker(properties, env)
    }

    @AfterAll
    fun close() {
        if (::broker.isInitialized) broker.close()
    }

    @Test
    fun failedCompletionAndReleaseLeaveLeaseButAllowIndependentPublication() {
        owner.execute("TRUNCATE outbox_events")
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        for (account in listOf(first, second)) db.forAccount(account, write = true) { measurements.connectionSummary(account) }
        owner.update("UPDATE outbox_events SET available_at=now()-interval '1 minute' WHERE user_id=?", first)
        owner.execute("""CREATE FUNCTION reject_completion() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN RAISE EXCEPTION 'synthetic completion failure'; END $$""")
        owner.execute("""CREATE TRIGGER reject_completion BEFORE UPDATE ON outbox_events FOR EACH ROW
            WHEN (OLD.user_id='$first' AND NEW.claim_id IS NULL) EXECUTE FUNCTION reject_completion()""")
        val registry = SimpleMeterRegistry()
        val publisher = HealthPublisher(broker, db, properties, registry, mapper)
        try {
            publisher.poll()
            assertThat(owner.queryForObject("""SELECT published_at IS NULL AND claim_id IS NOT NULL AND claimed_until>now()
                FROM outbox_events WHERE user_id=?""", Boolean::class.java, first)).isTrue()
            val last = broker.connection().jetStreamManagement()
                .getLastMessage(HealthBroker.STREAM, "cookie.events.health.connection_summary.changed.v1")
            assertThat(mapper.readTree(last.data).path("payload").path("userId").asString()).isEqualTo(second.toString())
            assertThat(registry.get("cookie.health.outbox.recovery.failures").counter().count()).isEqualTo(1.0)
        } finally {
            owner.execute("DROP TRIGGER reject_completion ON outbox_events")
        }
        owner.update("UPDATE outbox_events SET claimed_until=now()-interval '1 second' WHERE user_id=?", first)
        publisher.poll()
        assertThat(owner.queryForList("""SELECT attempt_count FROM outbox_events
            WHERE published_at IS NOT NULL AND claim_id IS NULL ORDER BY attempt_count""", Int::class.javaObjectType))
            .containsExactly(1, 2)
    }

    @Test
    fun quarantineFailureLeavesInvalidMessageForRetryWhileDeletionCommits() {
        val registry = SimpleMeterRegistry()
        val execution = HealthAssessmentExecution(measurements, AssessmentReceipts(properties, env, mapper), properties, mapper, env)
        val consumer = HealthConsumer(broker, properties, HealthDeletion(db, mapper), execution, measurements, db, registry)
        val connection = broker.connection()
        val stream = connection.jetStream()
        val invalid = """{"currentWeightKg":72.51,"allergies":["MILK"]}""".toByteArray()
        val seq = stream.publish(HealthAssessmentExecution.SUBJECT, invalid).seqno
        val user = UUID.randomUUID()
        stream.publish(HealthDeletion.SUBJECT, mapper.writeValueAsBytes(mapOf(
            "event_id" to UUID.randomUUID(), "event_type" to HealthDeletion.TYPE, "event_version" to 1,
            "producer" to "identity", "aggregate_type" to "account", "aggregate_id" to user,
            "occurred_at" to clock.instant(), "payload" to mapOf("accountId" to user,
                "deletionRequestId" to UUID.randomUUID(), "requestedAt" to clock.instant()),
        )))
        owner.execute("REVOKE INSERT ON message_quarantine FROM health_app")
        try {
            consumer.poll()
            assertThat(db.deleted(user)).isTrue()
            assertThat(owner.queryForObject("SELECT count(*) FROM message_quarantine", Int::class.java)).isZero()
            assertThat(registry.get("cookie.health.inbox.recovery.failures").counter().count()).isEqualTo(1.0)
        } finally {
            owner.execute("GRANT INSERT ON message_quarantine TO health_app")
        }
        await().atMost(Duration.ofSeconds(12)).untilAsserted {
            consumer.poll()
            assertThat(owner.queryForObject("SELECT count(*) FROM message_quarantine", Int::class.java)).isEqualTo(1)
            assertThat(connection.jetStreamManagement().getConsumerInfo(HealthBroker.STREAM, HealthDeletion.CONSUMER)
                .numAckPending).isZero()
        }
        val metadata = owner.queryForMap("SELECT * FROM message_quarantine")
        assertThat(metadata.keys).containsExactlyInAnyOrder("message_hash", "subject", "reason", "stream_sequence", "created_at")
        assertThat(metadata["message_hash"]).isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(invalid)))
        assertThat(metadata["subject"]).isEqualTo(HealthAssessmentExecution.SUBJECT)
        assertThat(metadata["reason"]).isEqualTo("invalid_assessment_command")
        assertThat(metadata["stream_sequence"]).isEqualTo(seq)
    }

    @Test
    fun timeoutDefersOnlyTheAffectedPurge() {
        val imports = HealthImports(measurements, clock)
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        for (user in listOf(first, second)) {
            val store = imports.register(user, UUID.randomUUID(), "HEALTH_CONNECT", "UTC")
            imports.startPurge(user, UUID.fromString(store.path("connectionId").asString()), UUID.randomUUID(), 1)
        }
        owner.update("UPDATE purge_jobs SET retry_at=now()-interval '1 minute' WHERE user_id=?", first)
        val manager = object : DataSourceTransactionManager(requireNotNull(db.jdbc.dataSource)) {
            var failOnce = true
            override fun doBegin(transaction: Any, definition: TransactionDefinition) {
                if (failOnce) {
                    failOnce = false
                    throw TransactionTimedOutException("synthetic transaction timeout")
                }
                super.doBegin(transaction, definition)
            }
        }
        val failing = HealthDatabase(db.jdbc, TransactionTemplate(manager))
        HealthImports(HealthMeasurements(failing, mapper, clock), clock).finishPurges()
        assertThat(owner.queryForObject("SELECT NOT completed AND retry_at>now() FROM purge_jobs WHERE user_id=?",
            Boolean::class.java, first)).isTrue()
        assertThat(owner.queryForObject("SELECT completed FROM purge_jobs WHERE user_id=?", Boolean::class.java, second)).isTrue()
    }

    companion object {
        @Container @JvmStatic val postgres = PostgreSQLContainer("postgres:18.6-alpine3.24")
        @Container @JvmStatic val nats = GenericContainer("nats:2.12-alpine").withCommand("-js").withExposedPorts(4222)
    }
}
