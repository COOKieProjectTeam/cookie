package com.cookie.progress

import io.nats.client.Connection
import io.nats.client.JetStreamManagement
import io.nats.client.JetStreamSubscription
import io.nats.client.Message
import io.nats.client.Nats
import io.nats.client.PullSubscribeOptions
import io.nats.client.api.AckPolicy
import io.nats.client.api.ConsumerConfiguration
import io.nats.client.api.DeliverPolicy
import io.nats.client.api.StreamConfiguration
import io.nats.client.api.StreamInfo
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.awaitility.Awaitility.await
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.json.JsonMapper
import java.time.Duration

@Tag("integration")
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProgressBrokerEvidenceTest {
    private lateinit var connection: Connection
    private lateinit var operator: JdbcTemplate
    private lateinit var store: ProgressStore
    private lateinit var gate: ProgressEvidenceGate
    private lateinit var subscription: JetStreamSubscription
    private val management get() = connection.jetStreamManagement()

    @BeforeAll
    fun start() {
        val source = DriverManagerDataSource(pg.jdbcUrl, pg.username, pg.password)
        operator = JdbcTemplate(source)
        operator.execute("CREATE ROLE progress_app LOGIN PASSWORD 'local-integration'")
        Flyway.configure().dataSource(source).load().migrate()
        val runtime = DriverManagerDataSource(pg.jdbcUrl, "progress_app", "local-integration")
        store = ProgressStore(JdbcTemplate(runtime), TransactionTemplate(DataSourceTransactionManager(runtime)), JsonMapper.builder().build())
        connection = Nats.connect("nats://${broker.host}:${broker.getMappedPort(4222)}")
    }

    @BeforeEach
    fun resetDatabase() {
        operator.execute("TRUNCATE progress_broker_checkpoint,progress_broker_receipts CASCADE")
        gate = ProgressEvidenceGate(store)
    }

    @AfterEach
    fun removeStream() {
        management.deleteStream(STREAM)
    }

    @AfterAll
    fun stop() = connection.close()

    private fun provision(maxAge: Duration = Duration.ofDays(7), maxMessages: Long = -1) {
        management.addStream(StreamConfiguration.builder().name(STREAM).subjects("cookie.events.>")
            .maxAge(maxAge).maxMessages(maxMessages).build())
        management.addOrUpdateConsumer(STREAM, ConsumerConfiguration.builder().durable(DURABLE)
            .filterSubjects(ProgressInbox.subjects.sorted()).ackPolicy(AckPolicy.Explicit).deliverPolicy(DeliverPolicy.All)
            .ackWait(Duration.ofMillis(250)).build())
        subscription = connection.jetStream().subscribe(null, PullSubscribeOptions.bind(STREAM, DURABLE))
        inspect()
        assertThat(gate.ready()).isTrue()
    }

    private fun inspect() = gate.inspect {
        ProgressEvidenceGate.BrokerState.observe(management, STREAM, DURABLE)
    }

    private fun publish(subject: String) = connection.jetStream().publish(subject, "test-event".toByteArray()).seqno

    private fun fetch() = subscription.fetch(1, TIMEOUT).single()

    private fun record(message: Message) {
        store.recordBrokerReceipt(message.metaData().streamSequence())
    }

    private fun restartAfterExpiry(last: Long) {
        await().atMost(Duration.ofSeconds(15)).until { management.getStreamInfo(STREAM).streamState.firstSequence > last }
        publish(UNRELATED)
        gate = ProgressEvidenceGate(store)
        inspect()
    }

    private fun reconciliationRequired() = operator.queryForObject(
        "SELECT reconciliation_required FROM progress_broker_checkpoint WHERE singleton", Boolean::class.java,
    )

    @Test
    fun lateAckAfterRedeliveryKeepsTheCommittedStreamPositionReadable() {
        provision()
        val position = publish(RELEVANT)
        val first = fetch()
        store.transactions.executeWithoutResult { record(first) }
        val second = fetch()
        assertThat(second.metaData().streamSequence()).isEqualTo(position)
        assertThat(second.metaData().consumerSequence()).isGreaterThan(first.metaData().consumerSequence())
        first.ackSync(TIMEOUT)
        val brokerState = management.getConsumerInfo(STREAM, DURABLE)
        assertThat(brokerState.ackFloor.consumerSequence).isEqualTo(second.metaData().consumerSequence())
        assertThat(brokerState.ackFloor.streamSequence).isEqualTo(position)
        assertThat(brokerState.numAckPending).isZero()
        inspect()
        assertThat(gate.ready()).isTrue()
    }

    @Test
    fun evictionBetweenStreamInfoRequestsDiscardsTheSampleAndAllowsRetry() {
        provision(maxMessages = 1)
        val first = publish(UNRELATED)
        inspect()
        val real = management
        val evictBeforeSecondInfo = object : JetStreamManagement by real {
            override fun getStreamInfo(streamName: String): StreamInfo {
                publish(UNRELATED) // The stream's limit evicts the already verified first message.
                return real.getStreamInfo(streamName)
            }
        }
        fun verifiedThrough() = operator.queryForObject(
            "SELECT verified_through FROM progress_broker_checkpoint WHERE singleton", Long::class.java,
        )
        assertThatThrownBy {
            gate.inspect { ProgressEvidenceGate.BrokerState.observe(evictBeforeSecondInfo, STREAM, DURABLE) }
        }.isInstanceOf(IllegalStateException::class.java)
        assertThat(reconciliationRequired()).isFalse()
        assertThat(verifiedThrough()).isEqualTo(first)
        inspect()
        assertThat(gate.ready()).isTrue()
        assertThat(verifiedThrough()).isEqualTo(first + 1)
    }

    @Test
    fun expiryOfAnObservedUnrelatedSuffixKeepsTheRestartedGateReadable() {
        provision(Duration.ofSeconds(3))
        publish(RELEVANT)
        val message = fetch()
        store.transactions.executeWithoutResult { record(message) }
        message.ackSync(TIMEOUT)
        inspect()
        assertThat(gate.ready()).isTrue()
        val unrelated = publish(UNRELATED)
        inspect()
        assertThat(gate.ready()).isTrue()
        restartAfterExpiry(unrelated)
        assertThat(gate.ready()).isTrue()
        assertThat(reconciliationRequired()).isFalse()
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun expiredRelevantMessageLatchesReconciliation(delivered: Boolean) {
        provision(Duration.ofSeconds(3))
        val position = publish(RELEVANT)
        if (delivered) assertThat(fetch().metaData().streamSequence()).isEqualTo(position)
        inspect()
        restartAfterExpiry(position)
        assertThat(gate.ready()).isFalse()
        assertThat(reconciliationRequired()).isTrue()
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun acknowledgedMessageWithRolledBackReceiptLatchesReconciliation(laterMessagePending: Boolean) {
        provision()
        publish(RELEVANT)
        val message = fetch()
        store.transactions.executeWithoutResult { tx ->
            record(message)
            tx.setRollbackOnly()
        }
        message.ackSync(TIMEOUT)
        if (laterMessagePending) publish(RELEVANT)
        inspect()
        assertThat(gate.ready()).isFalse()
        assertThat(reconciliationRequired()).isTrue()
    }

    companion object {
        private const val STREAM = "COOKIE_EVENTS"
        private const val DURABLE = "progress-v1"
        private const val RELEVANT = "cookie.events.health.weight.changed.v2"
        private const val UNRELATED = "cookie.events.progress.day.updated.v2"
        private val TIMEOUT = Duration.ofSeconds(5)
        @Container @JvmStatic val pg = PostgreSQLContainer("postgres:18-alpine")
        @Container @JvmStatic val broker = GenericContainer("nats:2.14.6-alpine3.22").withCommand("-js").withExposedPorts(4222)
    }
}
