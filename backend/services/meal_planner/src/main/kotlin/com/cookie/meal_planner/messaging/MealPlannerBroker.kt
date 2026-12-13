package com.cookie.meal_planner.messaging

import com.cookie.platform.messaging.DevelopmentJetStreamTopology
import com.cookie.platform.messaging.NatsConnectionLifecycle
import com.cookie.platform.messaging.NatsConnectionSettings
import com.cookie.meal_planner.config.MealPlannerProperties
import com.cookie.meal_planner.messaging.MealPlannerDeletion
import io.nats.client.Connection
import jakarta.annotation.PreDestroy
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component

@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = ["cookie.meal-planner.mode"], havingValue = "api", matchIfMissing = true)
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
            if (local && properties.provisionLocalBroker) DevelopmentJetStreamTopology.ensure(connection, STREAM, MealPlannerDeletion.CONSUMER,
                listOf(MealPlannerDeletion.SUBJECT))
        },
    )

    internal fun connectionOptions() = settings.options("cookie-meal-planner", "_INBOX.cookie.meal_planner")
    fun connection(): Connection = lifecycle.connection()
    @PreDestroy fun close() = lifecycle.close()
    companion object { const val STREAM = "COOKIE_EVENTS" }
}
