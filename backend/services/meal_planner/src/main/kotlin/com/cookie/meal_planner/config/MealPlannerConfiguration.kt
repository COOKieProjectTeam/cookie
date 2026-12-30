package com.cookie.meal_planner.config

import com.cookie.meal_planner.MealPlannerFailure
import com.cookie.meal_planner.security.IdentityTokens
import com.cookie.meal_planner.transport.mealPlannerError
import com.cookie.platform.web.BoundedHttpExchange
import com.cookie.platform.web.BoundedRequestBodyFilter
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.net.URI
import java.net.http.HttpClient
import java.time.Clock
import java.time.Duration

@ConfigurationProperties("cookie.meal-planner")
class MealPlannerProperties {
    var jwksUrl = "https://api.cookie.app/v1/auth/jwks"
    var issuer = "https://api.cookie.app"
    var audience = "cookie-api"
    var fixtureOrigin = ""
    var fixtureCredential = ""
    var mode = "api"
    var userOrigin = ""
    var recipeOrigin = ""
    var nutritionOrigin = ""
    var nutritionWorkloadPath = ""
    var userWorkloadPath = ""
    var recipeWorkloadPath = ""
    var workloadIssuer = ""
    var workloadJwksPath = ""
    var planningIssuer = ""
    var planningJwksPath = ""
    var combined = false
    var provisionLocalBroker = true
    var natsUrl = "nats://localhost:4222"
    var natsCredentialsPath = ""
    var natsTruststorePath = ""
    var natsTruststorePassword = ""
    var messagingEnabled = true
    var retentionReport = ""
}

@Configuration
@EnableScheduling
class MealPlannerConfiguration(environment: Environment) {
    init { require(!environment.containsProperty("api.base-path")) }
    @Bean
    @org.springframework.core.annotation.Order(org.springframework.core.Ordered.HIGHEST_PRECEDENCE)
    fun requestIds() = com.cookie.platform.web.RequestIdFilter()

    @Bean
    fun bodyLimit(mapper: tools.jackson.databind.ObjectMapper) =
        BoundedRequestBodyFilter(262144) { request, response ->
            response.setHeader("Cache-Control", "no-store")
            mapper.writeValue(response.outputStream, mealPlannerError(request, MealPlannerFailure("PAYLOAD_TOO_LARGE", 413)))
        }

    @Bean fun clock(): Clock = Clock.systemUTC()
    @Bean fun transactions(manager: PlatformTransactionManager) = TransactionTemplate(manager).apply {
        timeout = 30
        isolationLevel = org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED
    }

    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = ["cookie.meal-planner.mode"], havingValue = "api", matchIfMissing = true)
    fun tokens(properties: MealPlannerProperties, environment: Environment, clock: Clock, metrics: io.micrometer.core.instrument.MeterRegistry): IdentityTokens {
        val local = environment.activeProfiles.isNotEmpty() && environment.activeProfiles.all { it in setOf("dev","test") }
        val origin = URI.create(properties.jwksUrl)
        require(origin.rawPath == "/v1/auth/jwks" && properties.audience == "cookie-api")
        require(origin.host != null && origin.userInfo == null && origin.fragment == null && origin.query == null)
        require(origin.scheme == "https" || (local && origin.scheme == "http" && origin.host in setOf("localhost","127.0.0.1","[::1]")))
        val issuer = URI.create(properties.issuer)
        require(issuer.scheme == "https" && issuer.host != null && issuer.userInfo == null && issuer.query == null && issuer.fragment == null)
        require(properties.audience.length in 1..255 && properties.audience.none { it.isWhitespace() || it.isISOControl() })
        val http = BoundedHttpExchange(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER).build())
        val source = IdentityTokens.httpSource(origin, http)
        return IdentityTokens({
            metrics.counter("cookie.meal_planner.jwks.refresh").increment()
            source()
        }, properties.issuer, properties.audience, clock)
            .also { it.refresh() }
    }
}
