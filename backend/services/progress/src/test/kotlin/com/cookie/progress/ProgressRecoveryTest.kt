package com.cookie.progress

import com.cookie.platform.messaging.DevelopmentJetStreamTopology
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.nats.client.Nats
import io.nats.client.api.ConsumerConfiguration
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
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
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

@Tag("integration")
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProgressRecoveryTest {
    private val mapper = JsonMapper.builder().findAndAddModules().build()
    private lateinit var owner: JdbcTemplate
    private lateinit var store: ProgressStore
    private lateinit var metrics: SimpleMeterRegistry
    private lateinit var messaging: ProgressMessaging
    private lateinit var gate: ProgressEvidenceGate
    private val calendarClock = Clock.fixed(Instant.parse("2026-11-18T12:00:00Z"), ZoneOffset.UTC)
    private val url get() = "nats://${broker.host}:${broker.getMappedPort(4222)}"

    @BeforeAll
    fun migrate() {
        val admin = DriverManagerDataSource(pg.jdbcUrl, pg.username, pg.password)
        owner = JdbcTemplate(admin)
        owner.execute("CREATE ROLE progress_app LOGIN PASSWORD 'local-integration'")
        Flyway.configure().dataSource(admin).load().migrate()
        val runtime = DriverManagerDataSource(pg.jdbcUrl, "progress_app", "local-integration")
        store = ProgressStore(JdbcTemplate(runtime), TransactionTemplate(DataSourceTransactionManager(runtime)), mapper)
    }

    @BeforeEach
    fun start() {
        owner.execute("TRUNCATE progress_accounts,progress_broker_checkpoint,progress_broker_receipts,message_quarantine CASCADE")
        metrics = SimpleMeterRegistry()
        gate = ProgressEvidenceGate(store)
        messaging = ProgressMessaging(ProgressProperties().apply { natsUrl = url },
            MockEnvironment().apply { setActiveProfiles("test") }, store, ProgressInbox(store, mapper),
            ProgressCalendar(store, mapper, calendarClock), metrics, gate)
        messaging.inspectRetention()
        assertTrue(gate.ready())
    }

    @AfterEach
    fun stop() {
        messaging.shutdown()
        metrics.close()
        Nats.connect(url).use { it.jetStreamManagement().deleteStream(ProgressMessaging.STREAM) }
    }

    private fun connectionSummary(account: UUID) = mapper.writeValueAsBytes(mapOf(
        "event_id" to UUID.randomUUID(), "event_type" to "health.connection_summary.changed", "event_version" to 1,
        "producer" to "health", "aggregate_type" to "health_connections", "aggregate_id" to account,
        "aggregate_version" to 1, "occurred_at" to "2026-11-18T10:00:00Z",
        "payload" to mapOf("userId" to account, "activeConnectionCount" to 1),
    ))

    @Test
    fun staleCheckpointCannotAuthorizeAHeadersOnlyBatchBeforeInspection() {
        Nats.connect(url).use { connection ->
            val management = connection.jetStreamManagement()
            val stream = ProgressMessaging.STREAM
            val name = ProgressMessaging.DURABLE
            management.deleteConsumer(stream, name)
            val durable = management.addOrUpdateConsumer(stream, ConsumerConfiguration.builder()
                .durable(name).filterSubjects(ProgressInbox.subjects.sorted()).headersOnly(true).build())
            owner.update("UPDATE progress_broker_checkpoint SET consumer_created_at=?,reads_allowed=false",
                durable.creationTime.toInstant().truncatedTo(java.time.temporal.ChronoUnit.MICROS).sqlTime())
            connection.jetStream().publish(SUBJECT, connectionSummary(UUID.randomUUID()))
            messaging.consume()
            assertEquals(0, owner.queryForObject("SELECT count(*) FROM progress_broker_receipts", Int::class.java))
            assertEquals(0, owner.queryForObject("SELECT count(*) FROM message_quarantine", Int::class.java))
            assertTrue(owner.queryForObject("SELECT reconciliation_required FROM progress_broker_checkpoint", Boolean::class.java)!!)
            assertEquals(0L, management.getConsumerInfo(stream, name).ackFloor.consumerSequence)
        }
    }

    @Test
    fun replacementStreamCannotCommitUnderThePreviousEpochBetweenPolls() {
        Nats.connect(url).use { connection ->
            connection.jetStreamManagement().deleteStream(ProgressMessaging.STREAM)
            DevelopmentJetStreamTopology.ensure(connection, ProgressMessaging.STREAM, ProgressMessaging.DURABLE,
                ProgressInbox.subjects.sorted())
            connection.jetStream().publish(SUBJECT, byteArrayOf(1))
            messaging.consume()
            assertEquals(0, owner.queryForObject("SELECT count(*) FROM progress_broker_receipts", Int::class.java))
            assertEquals(0, owner.queryForObject("SELECT count(*) FROM message_quarantine", Int::class.java))
            assertFalse(gate.ready())
        }
    }

    @Test
    fun failedQuarantineHasNoReceiptAndDoesNotStopTheIndependentTail() {
        Nats.connect(url).use { connection ->
            val account = UUID.randomUUID()
            connection.jetStream().publish(SUBJECT, byteArrayOf(1))
            val envelope = connectionSummary(account)
            connection.jetStream().publish(SUBJECT, envelope)
            owner.execute("REVOKE INSERT ON message_quarantine FROM progress_app")
            try { messaging.consume() } finally { owner.execute("GRANT INSERT ON message_quarantine TO progress_app") }
            assertNotNull(store.latest(account, "health.connection_summary.changed", account.toString()))
            assertEquals(listOf(2L), owner.queryForList("SELECT stream_sequence FROM progress_broker_receipts", Long::class.java))
            assertEquals(1.0, metrics.counter("cookie.progress.inbox.recovery.failures").count())
            connection.jetStream().publish(SUBJECT, envelope)
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).until {
                messaging.consume()
                owner.queryForObject("SELECT count(*) FROM progress_broker_receipts", Int::class.java) == 3
            }
            assertEquals(1.0, metrics.counter("cookie.progress.inbox.duplicates").count())
            assertEquals(1, owner.queryForObject("""SELECT count(*) FROM message_quarantine q
                JOIN progress_broker_checkpoint c USING(stream_created_at) WHERE q.stream_sequence=1""", Int::class.java))
            assertEquals("health.connection_summary.changed", owner.queryForObject(
                "SELECT event_type FROM inbox_events WHERE event_id=?", String::class.java, mapper.readTree(envelope).uuid("event_id")))
        }
    }

    @Test
    fun leaseReleaseFailureIsCountedAndDoesNotBlockAnotherPublisherClaim() {
        val account = UUID.randomUUID()
        store.ensureAccount(account)
        val bad = UUID.randomUUID()
        val good = UUID.randomUUID()
        fun enqueue(id: UUID, subject: String) = owner.update(
            "INSERT INTO outbox_events(event_id,user_id,subject,envelope) VALUES (?,?,?,'{}')", id, account, subject)
        enqueue(bad, "invalid subject")
        enqueue(good, "cookie.events.progress.user_cut.requested.v1")
        owner.execute("""ALTER TABLE outbox_events ADD CONSTRAINT simulate_failed_release
            CHECK (event_id <> '$bad' OR attempts=0 OR claim_id IS NOT NULL)""")
        try { messaging.publish() } finally { owner.execute("ALTER TABLE outbox_events DROP CONSTRAINT simulate_failed_release") }
        assertTrue(owner.queryForObject("SELECT claimed_until IS NOT NULL FROM outbox_events WHERE event_id=?", Boolean::class.java, bad)!!)
        assertTrue(owner.queryForObject("SELECT published_at IS NOT NULL FROM outbox_events WHERE event_id=?", Boolean::class.java, good)!!)
        assertEquals(1.0, metrics.counter("cookie.progress.outbox.recovery.failures").count())
        owner.update("UPDATE outbox_events SET claimed_until=now(),attempts=0,available_at=now() WHERE event_id=?", bad)
        val before = owner.queryForObject("SELECT clock_timestamp()", java.time.OffsetDateTime::class.java)
        messaging.publish()
        assertTrue(owner.queryForObject("""SELECT last_error='publish_failed' AND claim_id IS NULL
            AND available_at >= ?::timestamptz + interval '1 second' FROM outbox_events WHERE event_id=?""", Boolean::class.java, before, bad)!!)
    }

    @Test
    fun legacyDayWithoutBaselineIsHeldWhileRecoveryRequestsCanPublish() {
        val account = UUID.randomUUID()
        store.ensureAccount(account)
        store.enqueue(account, "progress.day.updated", 2, "progress_day", account.toString(), mapper.createObjectNode())
        store.enqueue(account, "progress.user_replay.requested", 1, "progress_source", account.toString(), mapper.createObjectNode())
        messaging.publish()
        assertEquals(listOf("cookie.events.progress.day.updated.v2"), owner.queryForList(
            "SELECT subject FROM outbox_events WHERE published_at IS NULL", String::class.java))
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM outbox_events WHERE published_at IS NOT NULL", Int::class.java))
    }

    @Test
    fun samePositionAsLegacyQuarantineStillRecordsTheCurrentFailure() {
        owner.execute("INSERT INTO message_quarantine(stream_sequence,reason,event_hash) VALUES (1,'legacy','legacy')")
        Nats.connect(url).use { it.jetStream().publish(SUBJECT, byteArrayOf(1)) }
        messaging.consume()
        assertEquals(2, owner.queryForObject("SELECT count(*) FROM message_quarantine WHERE stream_sequence=1", Int::class.java))
    }

    @Test
    fun firstPublicationFailureWaitsAtLeastOneSecond() {
        val account = UUID.randomUUID()
        store.ensureAccount(account)
        owner.update("""INSERT INTO outbox_events(event_id,user_id,subject,envelope)
            VALUES (?,?,'invalid subject','{}')""", UUID.randomUUID(), account)
        val before = owner.queryForObject("SELECT clock_timestamp()", java.time.OffsetDateTime::class.java)
        messaging.publish()
        assertTrue(owner.queryForObject("""SELECT attempts=1 AND claim_id IS NULL AND published_at IS NULL
            AND available_at >= ?::timestamptz + interval '1 second' FROM outbox_events""", Boolean::class.java, before)!!)
    }

    @Test
    fun aLatchedMonitorStopsTheRemainingCalendarBatch() {
        // The JVM and the PostgreSQL container need not share a wall clock.
        val due = calendarClock.instant().minusSeconds(1).sqlTime()
        repeat(2) {
            owner.update("INSERT INTO progress_accounts(user_id,next_due_at) VALUES (?,?)", UUID.randomUUID(), due)
        }
        assertEquals(2, owner.queryForObject("SELECT count(*) FROM progress_accounts WHERE next_due_at<=?",
            Int::class.java, calendarClock.instant().sqlTime()))
        owner.execute("""CREATE FUNCTION block_after_calendar() RETURNS trigger LANGUAGE plpgsql AS '
            BEGIN UPDATE progress_broker_checkpoint SET reconciliation_required=true; RETURN NEW; END'""")
        owner.execute("""CREATE TRIGGER stop_calendar AFTER UPDATE OF next_due_at ON progress_accounts
            FOR EACH ROW EXECUTE FUNCTION block_after_calendar()""")
        try { messaging.calendar() } finally {
            owner.execute("DROP TRIGGER stop_calendar ON progress_accounts")
            owner.execute("DROP FUNCTION block_after_calendar()")
        }
        assertFalse(gate.ready())
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM progress_accounts WHERE next_due_at IS NOT NULL", Int::class.java))
    }

    @Test
    fun aLatchedMonitorStopsTheRemainingOutboxBatch() {
        val account = UUID.randomUUID()
        store.ensureAccount(account)
        repeat(2) { store.enqueue(account, "progress.user_cut.requested", 1, "progress_source", account.toString(), mapper.createObjectNode()) }
        owner.execute("""CREATE FUNCTION block_after_publish() RETURNS trigger LANGUAGE plpgsql AS '
            BEGIN UPDATE progress_broker_checkpoint SET reconciliation_required=true; RETURN NEW; END'""")
        owner.execute("""CREATE TRIGGER stop_batch AFTER UPDATE OF published_at ON outbox_events
            FOR EACH ROW EXECUTE FUNCTION block_after_publish()""")
        try { messaging.publish() } finally {
            owner.execute("DROP TRIGGER stop_batch ON outbox_events")
            owner.execute("DROP FUNCTION block_after_publish()")
        }
        assertFalse(gate.ready())
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM outbox_events WHERE published_at IS NULL", Int::class.java))
    }

    companion object {
        private const val SUBJECT = "cookie.events.health.connection_summary.changed.v1"
        @Container @JvmStatic val pg = PostgreSQLContainer("postgres:18-alpine")
        @Container @JvmStatic val broker = GenericContainer("nats:2.14.6-alpine3.22").withCommand("-js").withExposedPorts(4222)
    }
}
