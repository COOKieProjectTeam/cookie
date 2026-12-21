package com.cookie.identity.config

import com.cookie.identity.application.IdentityRateLimiter
import com.cookie.identity.application.SecondFactorHandler
import com.cookie.identity.application.ports.AccessTokenVerifier
import com.cookie.identity.application.ports.AccountNotices
import com.cookie.identity.application.ports.AccountRepository
import com.cookie.identity.application.ports.AuthenticatorSecrets
import com.cookie.identity.application.ports.CurrentTimeProvider
import com.cookie.identity.application.ports.PasswordHashing
import com.cookie.identity.application.ports.SecondFactorStore
import com.cookie.identity.application.ports.TransactionRunner
import com.cookie.identity.domain.PasswordPolicy
import com.cookie.identity.security.AccountSecurity
import com.cookie.identity.security.TotpAuthenticatorSecrets
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import java.security.SecureRandom

@Configuration(proxyBeanMethods = false)
class TwoFactorConfiguration {
    @Bean
    fun authenticatorSecrets(random: SecureRandom, environment: Environment, properties: IdentityProperties) =
        TotpAuthenticatorSecrets(
            random,
            environment.getProperty("cookie.identity.two-factor-key", ""),
            properties.rateLimitHmacKey,
            environment.acceptsProfiles(Profiles.of("dev", "test")),
        )

    @Bean
    fun secondFactorHandler(
        store: SecondFactorStore,
        secrets: AuthenticatorSecrets,
        accounts: AccountRepository,
        tokens: AccessTokenVerifier,
        security: AccountSecurity,
        policy: PasswordPolicy,
        hashing: PasswordHashing,
        limiter: IdentityRateLimiter,
        clock: CurrentTimeProvider,
        transactions: TransactionRunner,
        notices: AccountNotices,
    ) = SecondFactorHandler(
        store, secrets, accounts, tokens, security::requireSession, policy, hashing, limiter, clock, transactions, notices,
    )
}
