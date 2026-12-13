package com.cookie.meal_planner

import com.cookie.meal_planner.messaging.MealPlannerBroker
import com.cookie.meal_planner.messaging.MealPlannerDeletion

import io.nats.client.Connection
import io.nats.client.ErrorListener
import io.nats.client.JetStreamOptions
import io.nats.client.Nats
import io.nats.client.Options
import io.nats.client.PullSubscribeOptions
import io.nats.client.api.AckPolicy
import io.nats.client.api.ConsumerConfiguration
import io.nats.client.api.DeliverPolicy
import io.nats.client.api.StreamConfiguration
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.testcontainers.containers.GenericContainer
import org.testcontainers.images.builder.Transferable
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@Tag("integration")
@Testcontainers
class PlannerBrokerPermissionsTest {
    @Test
    fun runtimeCanReadAndAcknowledgeOnlyItsOwnDurable() {
        val stream = manifest.path("stream").asString()
        val durable = manifest.path("durable").asString()
        val filters = manifest.path("filter_subjects").values().map { it.asString() }
        val host = "${broker.host}:${broker.getMappedPort(4222)}"
        val ownerSubject = MealPlannerDeletion.SUBJECT
        val ownerData = "synthetic owner event".toByteArray()
        assertThat(stream).isEqualTo(MealPlannerBroker.STREAM)
        assertThat(durable).isEqualTo(MealPlannerDeletion.CONSUMER)
        assertThat(filters.toSet()).isEqualTo(setOf(MealPlannerDeletion.SUBJECT))
        assertThat(manifest.path("ack_policy").asString()).isEqualTo("explicit")
        assertThat(manifest.path("deliver_policy").asString()).isEqualTo("all")

        val trust = java.security.KeyStore.getInstance("PKCS12").apply {
            load(null,null)
            Files.newInputStream(tls.resolve("ca.pem")).use {
                setCertificateEntry("meal_planner-ca",java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(it))
            }
        }
        val store = tls.resolve("trust.p12")
        Files.newOutputStream(store).use { trust.store(it,"test-only".toCharArray()) }
        val production = MealPlannerBroker(com.cookie.meal_planner.config.MealPlannerProperties().apply {
            natsUrl = "tls://$host"
            natsCredentialsPath = Files.writeString(tls.resolve("fixture.creds"),"fixture uses local user accounts").toString()
            natsTruststorePath = store.toString()
            natsTruststorePassword = "test-only"
        },org.springframework.mock.env.MockEnvironment()).connectionOptions()
        fun secure(login: String) = Options.Builder().server("tls://$login:$login-fixture@$host")
            .sslContext(production.sslContext).dataPortType(production.dataPortType)
            .hostnameResolveMode(production.hostnameResolveMode()).connectionTimeout(production.connectionTimeout)
        Nats.connect(secure("admin").build()).use { admin ->
            val management = admin.jetStreamManagement()
            management.addStream(StreamConfiguration.builder().name(stream).subjects("cookie.events.>").build())
            management.addOrUpdateConsumer(stream, ConsumerConfiguration.builder().durable(durable)
                .filterSubjects(filters).ackPolicy(AckPolicy.Explicit).deliverPolicy(DeliverPolicy.All)
                .ackWait(Duration.ofSeconds(manifest.path("ack_wait_seconds").asLong()))
                .maxAckPending(manifest.path("max_ack_pending").asLong()).build())
            val source = admin.jetStream().publish(ownerSubject, ownerData)

            val errors = LinkedBlockingQueue<String>()
            val runtime = secure("meal_planner")
                .inboxPrefix("_INBOX.cookie.meal_planner").maxReconnects(0)
                .errorListener(object : ErrorListener {
                    override fun errorOccurred(connection: Connection, error: String) { errors.add(error) }
                }).build()
            Nats.connect(runtime).use { connection ->
                val timeout = Duration.ofSeconds(3)
                val options = JetStreamOptions.builder().requestTimeout(timeout).build()
                val info = connection.jetStreamManagement(options)
                assertThat(info.getConsumerInfo(stream, durable).name).isEqualTo(durable)
                val js = connection.jetStream(options)
                val subscription = js.subscribe(null, PullSubscribeOptions.bind(stream, durable))
                val message = subscription.fetch(1, timeout).single()
                assertThat(message.subject).isEqualTo(ownerSubject)
                assertThat(message.data).isEqualTo(ownerData)
                message.ackSync(timeout)
                val acknowledged = info.getConsumerInfo(stream, durable)
                assertThat(acknowledged.ackFloor.streamSequence).isGreaterThanOrEqualTo(source.seqno)
                assertThat(acknowledged.numAckPending).isZero()

                val forbidden = listOf(MealPlannerDeletion.SUBJECT, "cookie.events.meal_planner.changed.v1",
                    "\$JS.API.STREAM.INFO.$stream", "\$JS.API.CONSUMER.INFO.$stream.other",
                    "\$JS.ACK.$stream.other.1.1.1.1.0", "\$JS.ACK.domain.account.$stream.other.1.1.1.1.0")
                for (subject in forbidden) {
                    connection.publish(subject, "synthetic forbidden event".toByteArray())
                    connection.flush(timeout)
                    assertThat(errors.poll(3, TimeUnit.SECONDS)).contains("Permissions Violation", subject)
                }
                for (subject in listOf("cookie.events.>", "_INBOX.cookie.other.>")) {
                    connection.subscribe(subject)
                    connection.flush(timeout)
                    assertThat(errors.poll(3, TimeUnit.SECONDS)).contains("Permissions Violation", subject)
                }
                assertThat(management.getStreamInfo(stream).streamState.lastSequence).isEqualTo(source.seqno)
                val published=js.publish("cookie.events.meal.plan.notification.changed.v1","intent".toByteArray())
                assertThat(published.stream).isEqualTo(stream)
                val deniedRequests = mapOf(
                    "\$JS.API.STREAM.MSG.GET.$stream" to """{"seq":${source.seqno}}""",
                    "\$JS.API.CONSUMER.NAMES.$stream" to "{}",
                )
                for ((subject, body) in deniedRequests) {
                    assertThat(connection.request(subject, body.toByteArray(), Duration.ofMillis(500))).isNull()
                    assertThat(errors.poll(3, TimeUnit.SECONDS)).contains("Permissions Violation", subject)
                }
            }
        }
    }

    companion object {
        private val manifest = JsonMapper.builder().build().readTree(Files.readString(Path.of("ops", "jetstream.json")))
        private val permissions = JsonMapper.builder().build().readTree(Files.readString(Path.of("ops", "nats-permissions.json")))
        private val config = """
            jetstream {}
            tls { cert_file: "/tls/server.pem", key_file: "/tls/server.key" }
            authorization {
              users: [
                {user: admin, password: admin-fixture},
                {user: meal_planner, password: meal_planner-fixture, permissions: $permissions}
              ]
            }
        """.trimIndent()

        private val tls = Files.createTempDirectory("meal_planner-broker-").let { dir ->
            val python = if (System.getProperty("os.name").startsWith("Windows")) listOf("py","-3.13") else listOf("python3")
            val script = Path.of("../recipe/ops/dev-credentials.py").toAbsolutePath().toString()
            val process = ProcessBuilder(python+script).directory(dir.toFile()).inheritIO().start()
            check(process.waitFor(30,TimeUnit.SECONDS) && process.exitValue()==0)
            Files.walk(dir).use { paths -> paths.sorted().forEach { it.toFile().deleteOnExit() } }
            dir.resolve(".cache/recipe")
        }
        @Container @JvmStatic val broker = GenericContainer("nats:2.14.6-alpine3.22")
            .withCopyToContainer(Transferable.of(Files.readAllBytes(tls.resolve("server.pem"))),"/tls/server.pem")
            .withCopyToContainer(Transferable.of(Files.readAllBytes(tls.resolve("server.key"))),"/tls/server.key")
            .withCopyToContainer(Transferable.of(config), "/etc/nats/meal_planner.conf")
            .withCommand("-c", "/etc/nats/meal_planner.conf").withExposedPorts(4222)
    }
}
