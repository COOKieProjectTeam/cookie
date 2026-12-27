package com.cookie.identity.application

import com.cookie.identity.application.ports.AccountNotices
import com.cookie.identity.application.ports.AccountRepository
import com.cookie.identity.application.ports.ConfirmEmailUseCase
import com.cookie.identity.application.ports.CurrentTimeProvider
import com.cookie.identity.application.ports.IdentityEventRecorder
import com.cookie.identity.application.ports.IdGenerator
import com.cookie.identity.application.ports.LoginWithEmailUseCase
import com.cookie.identity.application.ports.LogoutUseCase
import com.cookie.identity.application.ports.PasswordHashing
import com.cookie.identity.application.ports.RefreshFamilyRepository
import com.cookie.identity.application.ports.RefreshTokenService
import com.cookie.identity.application.ports.RefreshSessionUseCase
import com.cookie.identity.application.ports.RegistrationAttemptRepository
import com.cookie.identity.application.ports.RegistrationSecretService
import com.cookie.identity.application.ports.SecondFactorGate
import com.cookie.identity.application.ports.TransactionRunner
import com.cookie.identity.domain.Account
import com.cookie.identity.domain.AccountStatus
import com.cookie.identity.domain.CanonicalEmail
import com.cookie.identity.domain.DeviceId
import com.cookie.identity.domain.InvalidInputException
import com.cookie.identity.domain.InvalidRegistrationProofException
import com.cookie.identity.domain.PasswordPolicy
import com.cookie.identity.domain.PasswordAuthenticationResult
import com.cookie.identity.domain.RefreshDecision
import com.cookie.identity.domain.RefreshFamilyRevokeReason
import com.cookie.identity.domain.RegistrationProof
import com.cookie.identity.domain.RegistrationTokenDecision
import java.util.UUID

class ConfirmEmailHandler(
    private val accounts: AccountRepository,
    private val attempts: RegistrationAttemptRepository,
    private val transactions: TransactionRunner,
    private val registrationSecrets: RegistrationSecretService,
    private val ids: IdGenerator,
    private val rateLimiter: IdentityRateLimiter,
    private val events: IdentityEventRecorder,
    private val currentTime: CurrentTimeProvider,
) : ConfirmEmailUseCase {
    override fun execute(rawToken: String, registrationProof: String, ip: String) {
        rateLimiter.confirmIp(ip)
        val proofHash = try {
            registrationSecrets.hashRegistrationProof(RegistrationProof.parse(registrationProof))
        } catch (_: InvalidRegistrationProofException) {
            throw InvalidActionTokenException()
        }
        val parsed = try {
            registrationSecrets.parseEmailVerificationToken(rawToken)
        } catch (_: InvalidTokenException) {
            throw InvalidActionTokenException()
        }
        val observed = attempts.findByTokenId(parsed.tokenId)
        val observedTokenHash = observed?.verificationTokenVerifierHash(parsed.tokenId)
        val tokenMatches = observedTokenHash != null &&
            registrationSecrets.verifierMatches(observedTokenHash, parsed.verifierHash)
        val proofMatches = observed != null &&
            registrationSecrets.verifierMatches(observed.registrationProofHash, proofHash)
        if (
            observed?.id == parsed.registrationAttemptId &&
            observed.tokenDecision(parsed.tokenId, tokenMatches, proofMatches, currentTime.now()) ==
            RegistrationTokenDecision.EXACT_RETRY
        ) {
            return
        }

        if (observed == null || observed.id != parsed.registrationAttemptId || !tokenMatches) {
            throw InvalidActionTokenException()
        }
        rateLimiter.confirm(parsed.tokenId.toString())
        if (!proofMatches) {
            throw InvalidActionTokenException()
        }
        val confirmed = transactions.required {
            accounts.lockRegistration(observed.email)
            val existingAccount = accounts.findByEmailForUpdate(observed.email)
            val attempt = attempts.findByTokenIdForUpdate(parsed.tokenId) ?: return@required false
            if (attempt.id != parsed.registrationAttemptId) return@required false
            val currentTokenHash = attempt.verificationTokenVerifierHash(parsed.tokenId) ?: return@required false
            val currentTokenMatches = registrationSecrets.verifierMatches(currentTokenHash, parsed.verifierHash)
            val currentProofMatches = registrationSecrets.verifierMatches(attempt.registrationProofHash, proofHash)
            val now = currentTime.now()
            when (attempt.tokenDecision(parsed.tokenId, currentTokenMatches, currentProofMatches, now)) {
                RegistrationTokenDecision.INVALID -> return@required false
                // Only the redeemed token and proof matter after completion. The address
                // can already be reassigned or scrubbed by the time we acquire the lock.
                RegistrationTokenDecision.EXACT_RETRY -> return@required true
                RegistrationTokenDecision.COMPLETE -> {
                    if (attempt.email != observed.email || existingAccount != null) return@required false
                }
            }
            val registration = Account.register(
                ids.next(),
                attempt.email,
                attempt.passwordHashForActivation(),
                now,
            )
            accounts.add(registration.account)
            val locale = attempt.locale
            attempt.complete(
                tokenId = parsed.tokenId,
                tokenVerifierMatches = currentTokenMatches,
                registrationProofMatches = currentProofMatches,
                accountId = registration.account.id,
                now = now,
            )
            attempts.save(attempt)
            attempts.abandonPendingByEmailExcept(attempt.email, attempt.id, now)
            events.accountActivated(registration.event.copy(locale = locale))
            true
        }
        if (!confirmed) throw InvalidActionTokenException()
    }
}

class LoginWithEmailHandler(
    private val accounts: AccountRepository,
    private val transactions: TransactionRunner,
    private val passwordPolicy: PasswordPolicy,
    private val passwordHashing: PasswordHashing,
    private val rateLimiter: IdentityRateLimiter,
    private val sessionIssuer: SessionIssuer,
    private val currentTime: CurrentTimeProvider,
    private val secondFactors: SecondFactorGate,
    private val notices: AccountNotices,
) : LoginWithEmailUseCase {
    override fun execute(
        rawEmail: String,
        password: String,
        rawDeviceId: String?,
        ip: String,
        secondFactor: String?,
    ): IssuedTokens {
        rateLimiter.loginIp(ip)
        val deviceId = DeviceId.parseOrNull(rawDeviceId)
        val normalizedPassword = passwordPolicy.prepareForAuthentication(password)
        val email = CanonicalEmail.parse(rawEmail)
        rateLimiter.loginEmail(email.value)

        var observed = accounts.findByEmail(email)
        repeat(MAX_SNAPSHOT_ATTEMPTS) {
            val passwordMatches = passwordHashing.matches(
                normalizedPassword.value,
                observed?.passwordHash ?: passwordHashing.dummyHash,
            )
            when (val outcome = transactions.required {
                val current = accounts.findByEmailForUpdate(email)
                if (!sameCredential(observed, current)) return@required LoginOutcome.Retry
                if (current == null) return@required LoginOutcome.Invalid
                val now = currentTime.now()
                when (current.authenticatePassword(passwordMatches, now)) {
                    PasswordAuthenticationResult.AUTHENTICATED -> {
                        secondFactors.requireValid(current.id, secondFactor, now)
                        accounts.save(current)
                        notices.login(current.email, now)
                        return@required LoginOutcome.Success(
                            sessionIssuer.createFamily(current.id, deviceId, now),
                        )
                    }
                    PasswordAuthenticationResult.REJECTED_WITH_RECORDED_FAILURE -> accounts.save(current)
                    PasswordAuthenticationResult.REJECTED -> Unit
                }
                LoginOutcome.Invalid
            }) {
                is LoginOutcome.Success -> return outcome.tokens
                LoginOutcome.Invalid -> throw InvalidCredentialsException()
                LoginOutcome.Retry -> observed = accounts.findByEmail(email)
            }
        }
        throw IdentityUnavailableException("Credential changed during authentication")
    }

    private fun sameCredential(observed: com.cookie.identity.domain.Account?, current: com.cookie.identity.domain.Account?): Boolean =
        observed?.id == current?.id && observed?.email == current?.email && observed?.passwordHash == current?.passwordHash

    private sealed interface LoginOutcome {
        data class Success(val tokens: IssuedTokens) : LoginOutcome
        data object Invalid : LoginOutcome
        data object Retry : LoginOutcome
    }

    companion object {
        private const val MAX_SNAPSHOT_ATTEMPTS = 2
    }
}

class RefreshSessionHandler(
    private val accounts: AccountRepository,
    private val families: RefreshFamilyRepository,
    private val transactions: TransactionRunner,
    private val refreshTokens: RefreshTokenService,
    private val rateLimiter: IdentityRateLimiter,
    private val sessionIssuer: SessionIssuer,
    private val currentTime: CurrentTimeProvider,
) : RefreshSessionUseCase {
    override fun execute(rawToken: String, idempotencyKey: UUID, ip: String): IssuedTokens {
        rateLimiter.refreshIp(ip)
        requireRandomUuidV4(idempotencyKey)
        val parsed = refreshTokens.parse(rawToken)
        val observed = families.findCredentialLookup(parsed.id) ?: throw InvalidTokenException()
        if (!refreshTokens.verifierMatches(observed.verifierHash, parsed.verifierHash)) {
            throw InvalidTokenException()
        }
        return transactions.required {
            val account = accounts.findByIdForUpdate(observed.accountId) ?: return@required RefreshOutcome.Invalid
            if (account.status != AccountStatus.ACTIVE) return@required RefreshOutcome.Invalid
            val family = families.findByCredentialIdForUpdate(parsed.id) ?: return@required RefreshOutcome.Invalid
            if (family.accountId != account.id) return@required RefreshOutcome.Invalid
            val expectedVerifier = family.verifierHashFor(parsed.id) ?: return@required RefreshOutcome.Invalid
            val matches = refreshTokens.verifierMatches(expectedVerifier, parsed.verifierHash)
            val now = currentTime.now()
            when (family.refreshDecision(parsed.id, matches, idempotencyKey, now)) {
                RefreshDecision.INVALID,
                RefreshDecision.STALE_RETRY,
                -> RefreshOutcome.Invalid
                RefreshDecision.TOKEN_REUSE -> {
                    // A verified reuse signal is security-critical: throttling must never
                    // prevent the family revocation from committing.
                    family.revoke(RefreshFamilyRevokeReason.TOKEN_REUSE_DETECTED, now)
                    families.save(family)
                    RefreshOutcome.Invalid
                }
                RefreshDecision.ROTATE -> {
                    // Only a new rotation spends the family business bucket. Exact replay
                    // remains recoverable after Retry-After or client process death.
                    rateLimiter.refresh(family.id.toString())
                    RefreshOutcome.Success(sessionIssuer.rotate(family, rawToken, idempotencyKey, now))
                }
                RefreshDecision.RETRY -> RefreshOutcome.Success(
                    sessionIssuer.retry(family, rawToken, idempotencyKey, now),
                )
            }
        }.let { outcome ->
            when (outcome) {
                is RefreshOutcome.Success -> outcome.tokens
                RefreshOutcome.Invalid -> throw InvalidTokenException()
            }
        }
    }

    private sealed interface RefreshOutcome {
        data class Success(val tokens: IssuedTokens) : RefreshOutcome
        data object Invalid : RefreshOutcome
    }

    private fun requireRandomUuidV4(value: UUID) {
        if (value.version() != UUID_V4 || value.variant() != RFC_4122_VARIANT) {
            throw InvalidInputException("Invalid refresh idempotency key")
        }
    }

    private companion object {
        const val UUID_V4 = 4
        const val RFC_4122_VARIANT = 2
    }
}

class LogoutHandler(
    private val families: RefreshFamilyRepository,
    private val transactions: TransactionRunner,
    private val refreshTokens: RefreshTokenService,
    private val rateLimiter: IdentityRateLimiter,
    private val currentTime: CurrentTimeProvider,
) : LogoutUseCase {
    override fun execute(rawToken: String, ip: String) {
        rateLimiter.logoutIp(ip)
        val parsed = try {
            refreshTokens.parse(rawToken)
        } catch (_: InvalidTokenException) {
            return
        }
        val observed = families.findCredentialLookup(parsed.id) ?: return
        if (!refreshTokens.verifierMatches(observed.verifierHash, parsed.verifierHash)) return
        transactions.requiredUnit {
            val family = families.findByCredentialIdForUpdate(parsed.id) ?: return@requiredUnit
            val expectedVerifier = family.verifierHashFor(parsed.id) ?: return@requiredUnit
            if (!refreshTokens.verifierMatches(expectedVerifier, parsed.verifierHash)) return@requiredUnit
            // A failed revocation must roll back its family debit. The IP ceiling remains independent.
            rateLimiter.logout(family.id.toString())
            val now = currentTime.now()
            family.revoke(RefreshFamilyRevokeReason.LOGOUT, now)
            families.save(family)
        }
    }
}
