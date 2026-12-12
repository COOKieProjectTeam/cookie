package com.cookie.media

import com.cookie.platform.web.BoundedRequestBodyFilter
import com.cookie.platform.web.RequestIdFilter
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper
import java.time.Clock

@ConfigurationProperties("cookie.media")
class MediaProperties {
    var issuer = "https://api.cookie.app"
    var audience = "cookie-api"
    var jwksPath = ""
    var workloadIssuer = ""
    var workloadJwksPath = ""
    var natsUrl = "nats://localhost:4222"
    var natsCredentialsPath = ""
    var natsTruststorePath = ""
    var natsTruststorePassword = ""
    var provisionLocalBroker = true
}

@Configuration(proxyBeanMethods = false)
internal class MediaConfiguration(environment: Environment) {
    init {
        require(environment.getProperty("api.base-path") == null) { "api.base-path must remain unset" }
    }

    @Bean fun clock(): Clock = Clock.systemUTC()
    @Bean fun transactions(manager: PlatformTransactionManager) = TransactionTemplate(manager).apply { timeout = 5 }
    @Bean fun requestIds() = FilterRegistrationBean(RequestIdFilter()).apply { order = 0 }
    @Bean fun mediaHeaders() = FilterRegistrationBean(MediaFilter()).apply { order = 1 }
    @Bean fun mediaBodyLimit(mapper: ObjectMapper) = FilterRegistrationBean(
        BoundedRequestBodyFilter(16 * 1024) { request, response ->
            mapper.writeValue(response.outputStream, mediaError(request, "PAYLOAD_TOO_LARGE"))
        },
    ).apply { order = 2 }
}
