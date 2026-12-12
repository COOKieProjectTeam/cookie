package com.cookie.food_catalog.configuration

import com.cookie.food_catalog.security.IdentityTokens
import com.cookie.platform.web.BoundedHttpExchange
import com.cookie.platform.web.BoundedRequestBodyFilter
import com.cookie.platform.web.RequestIdFilter
import com.cookie.food_catalog.api.catalogError
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.net.URI
import java.net.http.HttpClient
import java.time.Clock
import java.time.Duration

@ConfigurationProperties("cookie.catalog")
class FoodCatalogProperties {
    var jwksUrl = "https://api.cookie.app/v1/auth/jwks"
    var issuer = "https://api.cookie.app"
    var audience = "cookie-api"
    var contact = ""
    var egress = ""
    var hmac = ""
    var durableCreatedAt = ""
    var durableVerifiedAt = ""
    var durableAckFloor = -1L
    var journal = ""
    var exclusiveIp = false
    var provisionLocalBroker = false
    var natsUrl = "nats://localhost:4222"
    var natsCredentialsPath = ""
    var natsTruststorePath = ""
    var natsTruststorePassword = ""

}

@Configuration
@EnableScheduling
class FoodCatalogConfiguration {
    @Bean fun requestIds() = FilterRegistrationBean(RequestIdFilter()).apply { order = 0 }
    @Bean fun bodyLimit(mapper: tools.jackson.databind.ObjectMapper) = FilterRegistrationBean(
        BoundedRequestBodyFilter(256 * 1024) { request, response ->
            response.setHeader("Cache-Control", "no-store")
            mapper.writeValue(response.outputStream, catalogError(request, "PAYLOAD_TOO_LARGE"))
        },
    ).apply { order = 1 }
    @Bean fun clock(): Clock = Clock.systemUTC()
    @Bean fun transactions(manager: PlatformTransactionManager) = TransactionTemplate(manager).apply { timeout = 8 }

    @Bean
    fun tokens(properties: FoodCatalogProperties, environment: Environment, clock: Clock): IdentityTokens {
        val local = environment.acceptsProfiles(Profiles.of("dev", "test"))
        require(!environment.containsProperty("api.base-path"))
        require(properties.hmac.length >= 32 && properties.egress.matches(Regex("[a-zA-Z0-9_-]{1,64}")))
        require(properties.journal.isNotBlank() == properties.exclusiveIp)
        require(properties.contact.all { it.code in 33..126 } && properties.contact.length <= 200)
        if (!local) {
            require(!properties.provisionLocalBroker && properties.contact.isNotBlank())
            require(properties.durableAckFloor >= 0)
            require(!java.time.Instant.parse(properties.durableVerifiedAt)
                .isBefore(java.time.Instant.parse(properties.durableCreatedAt)))
            val db = environment.getRequiredProperty("spring.datasource.url")
            val jdbc = URI.create(db.removePrefix("jdbc:"))
            require(db.startsWith("jdbc:postgresql://") && jdbc.host != null && jdbc.userInfo == null &&
                jdbc.rawQuery == "sslmode=verify-full" && jdbc.fragment == null && jdbc.path == "/food_catalog")
            require(environment.getProperty("spring.datasource.hikari.maximum-pool-size",Int::class.java,10) <= 10)
            require(!environment.containsProperty("spring.datasource.hikari.jdbc-url"))
            require(environment.getProperty("spring.datasource.username") == "food_catalog_runtime")
            require(!environment.getProperty("spring.datasource.password").isNullOrBlank())
            val redis = URI.create(environment.getRequiredProperty("spring.data.redis.url"))
            require(redis.scheme == "rediss" && redis.host != null && !redis.userInfo.isNullOrBlank() && redis.query == null)
        }
        val origin = URI.create(properties.jwksUrl)
        require(origin.host != null && origin.userInfo == null && origin.fragment == null && origin.query == null)
        require(origin.path == "/v1/auth/jwks")
        require(origin.scheme == "https" || (local && origin.scheme == "http"))
        val issuer = URI.create(properties.issuer)
        require(issuer.scheme == "https" && issuer.host != null && issuer.userInfo == null && issuer.query == null && issuer.fragment == null)
        require(properties.audience.length in 1..255 && properties.audience.none { it.isWhitespace() || it.isISOControl() })
        val http = BoundedHttpExchange(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER).build())
        return IdentityTokens(IdentityTokens.httpSource(origin, http), properties.issuer, properties.audience, clock)
            .also { it.refresh() }
    }
}
