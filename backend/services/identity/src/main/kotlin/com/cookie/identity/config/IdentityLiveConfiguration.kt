package com.cookie.identity.config

import com.cookie.identity.application.IdentityUnavailableException
import com.cookie.identity.domain.RussianEmailAdmissionPolicy
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.JdbcTemplate

@Configuration(proxyBeanMethods = false)
class IdentityLiveConfiguration(private val jdbc: JdbcTemplate) {
    fun russianDomainsOnly(): Boolean =
        jdbc.query("SELECT russian_domains_only FROM identity_runtime_config WHERE singleton",
            { row, _ -> row.getBoolean(1) },
        ).singleOrNull() ?: throw IdentityUnavailableException("Missing Identity runtime policy")

    @Bean
    fun emailAdmissionPolicy() = RussianEmailAdmissionPolicy(::russianDomainsOnly)
}
