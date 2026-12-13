package com.cookie.meal_planner

import com.github.dockerjava.api.model.ExposedPort
import com.cookie.meal_planner.messaging.MealPlannerBroker
import com.cookie.meal_planner.messaging.MealPlannerDeletion
import com.cookie.platform.messaging.DevelopmentJetStreamTopology
import io.nats.client.Connection
import io.nats.client.Nats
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
        fun connect(): Connection {
            // Docker can assign a different host port after a restart.
            val ports = broker.dockerClient.inspectContainerCmd(broker.containerId).exec().networkSettings.ports.bindings
            val port = requireNotNull(ports[ExposedPort.tcp(4222)]).first().hostPortSpec
            return Nats.connect("nats://"+broker.host+":"+port)
        }
        val created = connect().use { connection ->
            DevelopmentJetStreamTopology.ensure(connection, stream, name, subjects)
            val manager = connection.jetStreamManagement()
            val original = manager.getConsumerInfo(stream, name).creationTime.toInstant()
            // Simulate a second API process connecting before a cold broker restart.
            DevelopmentJetStreamTopology.ensure(connection, stream, name, subjects)
            check(manager.getConsumerInfo(stream, name).creationTime.toInstant() == original)
            original
        }
        repeat(2) {
            broker.dockerClient.restartContainerCmd(broker.containerId).exec()
            val deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos()
            while (true) {
                val restored = runCatching {
                    connect().use { connection ->
                        val manager = connection.jetStreamManagement()
                        val epoch = manager.getConsumerInfo(stream, name).creationTime.toInstant()
                        DevelopmentJetStreamTopology.ensure(connection, stream, name, subjects)
                        epoch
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
            check(manager.getConsumerInfo(stream, name).creationTime.toInstant() != created)
        }
    }
}
