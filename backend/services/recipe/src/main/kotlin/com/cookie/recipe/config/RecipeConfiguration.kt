package com.cookie.recipe.config

import com.cookie.recipe.RecipeFailure
import com.cookie.recipe.security.IdentityTokens
import com.cookie.recipe.transport.recipeError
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

@ConfigurationProperties("cookie.recipe")
class RecipeProperties {
    var jwksUrl = "https://api.cookie.app/v1/auth/jwks"
    var issuer = "https://api.cookie.app"
    var audience = "cookie-api"
    var localPro: List<java.util.UUID> = emptyList()
    var fixtureOrigin = ""
    var fixtureCredentialPath = ""
    var plannerOrigin = ""
    var plannerWorkloadPath = ""
    var userOrigin = ""
    var userWorkloadPath = ""
    var planningIssuer = ""
    var planningJwksPath = ""
    var workloadIssuer = ""
    var workloadJwksPath = ""
    var mode = "api"
    var cursorKey = ""
    var provisionLocalBroker = true
    var natsUrl = "nats://localhost:4222"
    var natsCredentialsPath = ""
    var natsTruststorePath = ""
    var natsTruststorePassword = ""
    var messagingEnabled = true
    var retentionReport = ""
    var photoHosts: Set<String> = emptySet()
}

@Configuration
@EnableScheduling
class RecipeConfiguration(environment: Environment) {
    init { require(!environment.containsProperty("api.base-path")) }
    @Bean
    @org.springframework.core.annotation.Order(org.springframework.core.Ordered.HIGHEST_PRECEDENCE)
    fun requestIds() = com.cookie.platform.web.RequestIdFilter()

    @Bean
    fun bodyLimit(properties: RecipeProperties, mapper: tools.jackson.databind.ObjectMapper) =
        BoundedRequestBodyFilter(if (properties.mode == "operator") 8388608 else 262144) { request, response ->
            response.setHeader("Cache-Control", "no-store")
            mapper.writeValue(response.outputStream, recipeError(request, RecipeFailure("PAYLOAD_TOO_LARGE", 413)))
        }

    @Bean
    fun entitlements(properties: RecipeProperties, environment: Environment): com.cookie.recipe.application.EntitlementProvider {
        val local = environment.activeProfiles.all { it in setOf("dev","test") } && environment.activeProfiles.isNotEmpty()
        require(local || properties.localPro.isEmpty())
        return com.cookie.recipe.application.EntitlementProvider { id, _ ->
            com.cookie.recipe.application.RecipeEntitlements(if (local && id in properties.localPro) java.time.Instant.MAX else null)
        }
    }

    @Bean fun clock(): Clock = Clock.systemUTC()
    @Bean fun transactions(manager: PlatformTransactionManager) = TransactionTemplate(manager).apply {
        timeout = 30
        isolationLevel = org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED
    }

    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = ["cookie.recipe.mode"], havingValue = "api", matchIfMissing = true)
    fun tokens(properties: RecipeProperties, environment: Environment, clock: Clock, metrics: io.micrometer.core.instrument.MeterRegistry): IdentityTokens {
        val local = environment.activeProfiles.isNotEmpty() && environment.activeProfiles.all { it in setOf("dev","test") }
        val origin = URI.create(properties.jwksUrl)
        require(origin.rawPath == "/v1/auth/jwks" && properties.audience == "cookie-api")
        require(origin.host != null && origin.userInfo == null && origin.fragment == null && origin.query == null)
        require(origin.scheme == "https" || (local && origin.scheme == "http"))
        val issuer = URI.create(properties.issuer)
        require(issuer.scheme == "https" && issuer.host != null && issuer.userInfo == null && issuer.query == null && issuer.fragment == null)
        require(properties.audience.length in 1..255 && properties.audience.none { it.isWhitespace() || it.isISOControl() })
        val http = BoundedHttpExchange(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER).build())
        val source = IdentityTokens.httpSource(origin, http)
        return IdentityTokens({
            metrics.counter("cookie.recipe.jwks.refresh").increment()
            source()
        }, properties.issuer, properties.audience, clock)
            .also { it.refresh() }
    }
}
