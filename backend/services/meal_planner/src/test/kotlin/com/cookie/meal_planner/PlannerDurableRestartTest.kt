package com.cookie.meal_planner

import com.github.dockerjava.api.model.ExposedPort
import com.cookie.meal_planner.messaging.MealPlannerBroker
import com.cookie.meal_planner.messaging.MealPlannerDeletion
import com.cookie.meal_planner.messaging.PlannerCalendarUpdates
import com.cookie.platform.messaging.DevelopmentJetStreamTopology
import io.nats.client.Connection
import io.nats.client.Nats
import io.nats.client.PullSubscribeOptions
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Duration

@Tag("integration")
@Testcontainers
class PlannerDurableRestartTest {
    @Container
    val broker = GenericContainer("nats:2.14.6-alpine3.22")
        .withCommand("-js", "-sd", "/data").withExposedPorts(4222)

    @Test
    fun repeatedProvisioningPreservesDurableEpochOnDisk() {
        val stream = MealPlannerBroker.STREAM
        val name = MealPlannerDeletion.CONSUMER
        val subjects = listOf(MealPlannerDeletion.SUBJECT)
        val calendar = PlannerCalendarUpdates.CONSUMER
        val profileSubjects = listOf(PlannerCalendarUpdates.SUBJECT)
        fun connect(): Connection {
            // Docker can assign a different host port after a restart.
            val ports = broker.dockerClient.inspectContainerCmd(broker.containerId).exec().networkSettings.ports.bindings
            val port = requireNotNull(ports[ExposedPort.tcp(4222)]).first().hostPortSpec
            return Nats.connect("nats://"+broker.host+":"+port)
        }
        fun provision(connection: Connection) {
            DevelopmentJetStreamTopology.ensure(connection, stream, name, subjects)
            DevelopmentJetStreamTopology.ensure(connection, stream, calendar, profileSubjects)
        }
        fun epochs(connection: Connection) = listOf(name, calendar).associateWith {
            connection.jetStreamManagement().getConsumerInfo(stream, it).creationTime.toInstant()
        }
        val created = connect().use { connection ->
            // Upgrade the original deletion-only installation with a profile update still in the stream.
            DevelopmentJetStreamTopology.ensure(connection, stream, name, subjects)
            val manager = connection.jetStreamManagement()
            val original = manager.getConsumerInfo(stream, name).creationTime.toInstant()
            val js = connection.jetStream()
            js.publish(PlannerCalendarUpdates.SUBJECT, "calendar".toByteArray())
            js.publish(MealPlannerDeletion.SUBJECT, "delete".toByteArray())
            val subscription = js.subscribe(null, PullSubscribeOptions.bind(stream, name))
            val timeout = Duration.ofSeconds(3)
            val message = subscription.fetch(1, timeout).single()
            check(message.subject == MealPlannerDeletion.SUBJECT)
            message.ackSync(timeout)
            provision(connection)
            val initial = epochs(connection)
            check(initial.getValue(name) == original)
            provision(connection)
            check(epochs(connection) == initial)
            initial
        }
        repeat(2) {
            broker.dockerClient.restartContainerCmd(broker.containerId).exec()
            val deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos()
            while (true) {
                val restored = runCatching {
                    connect().use { connection ->
                        val manager = connection.jetStreamManagement()
                        val before = epochs(connection)
                        provision(connection)
                        val deletion = manager.getConsumerInfo(stream, name)
                        check(deletion.numPending == 0L && deletion.numAckPending == 0L)
                        check(manager.getConsumerInfo(stream, calendar).numPending == 1L)
                        check(epochs(connection) == before)
                        before
                    }
                }
                if (restored.isSuccess) {
                    check(restored.getOrThrow() == created) { "Persisted delivery epoch changed after reprovisioning" }
                    break
                }
                if (System.nanoTime() >= deadline) throw requireNotNull(restored.exceptionOrNull())
                Thread.sleep(150)
            }
        }
        // A genuine change of subscribed subjects must still be applied.
        connect().use { connection ->
            val expanded = subjects + "cookie.events.test.v1"
            DevelopmentJetStreamTopology.ensure(connection, stream, name, expanded)
            val manager = connection.jetStreamManagement()
            check(manager.getConsumerInfo(stream, name).consumerConfiguration.filterSubjects.orEmpty().toSet() == expanded.toSet())
            manager.deleteConsumer(stream, name)
            DevelopmentJetStreamTopology.ensure(connection, stream, name, subjects)
            check(manager.getConsumerInfo(stream, name).creationTime.toInstant() != created.getValue(name))
            check(manager.getConsumerInfo(stream, calendar).creationTime.toInstant() == created.getValue(calendar))
            check(manager.getConsumerInfo(stream, calendar).numPending == 1L)
        }
    }
}
