package com.cookie.identity.config

import com.cookie.identity.application.EmailActions
import com.cookie.identity.application.EmailCodes
import com.cookie.identity.application.IdentityRateLimiter
import com.cookie.identity.application.ports.AccessTokenVerifier
import com.cookie.identity.application.ports.AccountNotices
import com.cookie.identity.application.ports.AccountRepository
import com.cookie.identity.application.ports.CurrentTimeProvider
import com.cookie.identity.application.ports.EmailActionMail
import com.cookie.identity.application.ports.EmailChallengeStore
import com.cookie.identity.application.ports.IdGenerator
import com.cookie.identity.application.ports.IdentityEventRecorder
import com.cookie.identity.application.ports.PasswordHashing
import com.cookie.identity.application.ports.RateLimitScopeHasher
import com.cookie.identity.application.ports.RefreshFamilyRepository
import com.cookie.identity.application.ports.SecondFactorGate
import com.cookie.identity.application.ports.TransactionRunner
import com.cookie.identity.domain.PasswordPolicy
import com.cookie.identity.domain.RussianEmailAdmissionPolicy
import com.cookie.identity.security.AccountSecurity
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.security.SecureRandom

@Configuration(proxyBeanMethods = false)
class EmailActionConfiguration {
    @Bean
    fun emailActions(
        accounts: AccountRepository,
        challenges: EmailChallengeStore,
        families: RefreshFamilyRepository,
        transactions: TransactionRunner,
        events: IdentityEventRecorder,
        mail: EmailActionMail,
        notices: AccountNotices,
        random: SecureRandom,
        hasher: RateLimitScopeHasher,
        ids: IdGenerator,
        clock: CurrentTimeProvider,
        limits: IdentityRateLimiter,
        admission: RussianEmailAdmissionPolicy,
        passwords: PasswordPolicy,
        hashes: PasswordHashing,
        tokens: AccessTokenVerifier,
        security: AccountSecurity,
        secondFactors: SecondFactorGate,
    ) = EmailActions(
        accounts, challenges, families, transactions, events, mail, notices, EmailCodes(random, hasher),
        ids, clock, limits, admission, passwords, hashes, tokens, security::requireActive, secondFactors,
    )
}
