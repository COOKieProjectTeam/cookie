package com.cookie.meal_planner.messaging

import com.cookie.platform.messaging.DevelopmentJetStreamTopology
import com.cookie.platform.messaging.NatsConnectionLifecycle
import com.cookie.platform.messaging.NatsConnectionSettings
import com.cookie.meal_planner.config.MealPlannerProperties
import io.nats.client.Connection
import jakarta.annotation.PreDestroy
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component

@Component
class MealPlannerBroker(properties: MealPlannerProperties, environment: Environment) {
    internal val local = environment.activeProfiles.isNotEmpty() && environment.activeProfiles.all { it in setOf("dev","test") }
    private val settings = NatsConnectionSettings(properties.natsUrl, local, properties.natsCredentialsPath,
        properties.natsTruststorePath, properties.natsTruststorePassword)

    init {
        if (!local) require(properties.messagingEnabled) { "Production MealPlanner messaging must be enabled" }
        settings.validate()
    }

    private val lifecycle = NatsConnectionLifecycle(
        options = ::connectionOptions,
        initialize = { connection ->
            if (local && properties.provisionLocalBroker && properties.mode=="api") {
                DevelopmentJetStreamTopology.ensure(connection, STREAM, MealPlannerDeletion.CONSUMER,
                    listOf(MealPlannerDeletion.SUBJECT))
                for (source in AssignmentFacts.Source.entries)
                    DevelopmentJetStreamTopology.ensure(connection,STREAM,source.durable,listOf(source.subject))
                DevelopmentJetStreamTopology.ensure(connection, STREAM, PlannerCalendarUpdates.CONSUMER,
                    listOf(PlannerCalendarUpdates.SUBJECT))
            }
        },
    )

    internal fun connectionOptions() = settings.options("cookie-meal-planner", "_INBOX.cookie.meal_planner")
    fun connection(): Connection = lifecycle.connection()
    @PreDestroy fun close() = lifecycle.close()
    companion object {
        const val STREAM = "COOKIE_EVENTS"
    }
}
