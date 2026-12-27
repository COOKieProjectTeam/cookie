package com.cookie.identity.security

import com.cookie.identity.application.InvalidAccessTokenException
import com.cookie.identity.application.InvalidCredentialsException
import com.cookie.identity.application.InvalidRequestException
import com.cookie.identity.application.RateLimitExceededException
import com.cookie.identity.application.VerifiedAccessToken
import com.cookie.identity.application.ports.AccountNotices
import com.cookie.identity.application.ports.AccountRepository
import com.cookie.identity.application.ports.CurrentTimeProvider
import com.cookie.identity.application.ports.PasswordHashing
import com.cookie.identity.application.ports.RateLimitRepository
import com.cookie.identity.application.ports.RateLimitScopeHasher
import com.cookie.identity.application.ports.RefreshFamilyRepository
import com.cookie.identity.application.ports.SecondFactorGate
import com.cookie.identity.application.ports.TransactionRunner
import com.cookie.identity.domain.Account
import com.cookie.identity.domain.PasswordPolicy
import com.cookie.identity.persistence.AccountSettingsRepository
import com.cookie.identity.persistence.DeletionEvidence
import org.springframework.stereotype.Service
import java.time.Duration
import java.util.UUID

@Service
class AccountManagement(
    private val sessions: AccountSecurity,
    private val clock: CurrentTimeProvider,
    private val accounts: AccountRepository,
    private val hashing: PasswordHashing,
    private val policy: PasswordPolicy,
    private val families: RefreshFamilyRepository,
    private val secondFactors: SecondFactorGate,
    private val notices: AccountNotices,
    private val transactions: TransactionRunner,
    private val settings: AccountSettingsRepository,
    private val limits: RateLimitRepository,
    private val scopes: RateLimitScopeHasher,
) {
    fun account() = transactions.required {
        val owner = sessions.requireActive(sessions.bearer())
        val email = accounts.findById(owner)?.email ?: throw InvalidAccessTokenException()
        AccountDetails(owner, email.value, secondFactors.isEnabled(owner))
    }

    fun listSessions() = transactions.required {
        val session = sessions.requireSession(sessions.bearer())
        settings.activeSessions(session.accountId, requireNotNull(session.sid))
    }

    fun changePassword(current: String, replacement: String, code: String?, ip: String) {
        limit("settings", "ip", ip, 50)
        val next = policy.prepareForRegistration(replacement).value
        if (policy.prepareForAuthentication(current).value == next) throw InvalidRequestException()
        val snapshot = verifyPassword(current)
        val hash = hashing.encode(next)
        withReauthentication(snapshot, code) { account ->
            settings.replacePassword(account.id, snapshot.version, hash)
            val now = clock.now()
            families.revokeAllForAccount(account.id, now)
            notices.passwordChanged(account.email, now)
        }
    }

    fun revoke(current: String, code: String?, target: UUID?, all: Boolean, ip: String) {
        limit("settings", "ip", ip, 50)
        if (all == (target != null)) throw InvalidRequestException()
        withReauthentication(verifyPassword(current), code) { owner ->
            if (all) families.revokeAllForAccount(owner.id, clock.now())
            else settings.revokeOne(owner.id, requireNotNull(target))
        }
    }

    fun receipt(secret: String, ip: String): DeletionEvidence? {
        limit("receipt", "ip", ip, 60)
        return settings.receipt(com.cookie.identity.application.deletionStatusHash(secret))
    }

    // Hashes are expensive. Verify against a snapshot, then recheck its version
    // under the account lock before consuming the factor or changing anything.
    private fun verifyPassword(password: String): CredentialSnapshot {
        val bearer = sessions.bearer()
        val user = transactions.required { sessions.requireSession(bearer) }
        limit("settings", "account", user.accountId.toString(), 10)
        val normalized = policy.prepareForAuthentication(password)
        val version = settings.credentialVersion(user.accountId)
        val account = accounts.findById(user.accountId) ?: throw InvalidAccessTokenException()
        if (!hashing.matches(normalized.value, account.passwordHash)) {
            // Revocation during hashing takes precedence over the password result, just as on success.
            transactions.required { sessions.requireActive(bearer) }
            throw InvalidCredentialsException()
        }
        return CredentialSnapshot(user, bearer, version)
    }

    private fun withReauthentication(snapshot: CredentialSnapshot, code: String?, action: (Account) -> Unit) {
        transactions.requiredUnit {
            val owner = sessions.requireActive(snapshot.bearer)
            if (owner != snapshot.user.accountId || snapshot.version != settings.credentialVersion(owner)) {
                throw InvalidCredentialsException()
            }
            val account = accounts.findById(owner) ?: throw InvalidAccessTokenException()
            secondFactors.requireValid(owner, code, clock.now())
            action(account)
        }
    }

    private fun limit(operation: String, scope: String, value: String, max: Int) {
        val bucket = limits.consume("$operation:$scope:" + scopes.hash(scope, value), Duration.ofMinutes(15))
        if (bucket.attemptCount > max) throw RateLimitExceededException(bucket.retryAfterSeconds)
    }

    private class CredentialSnapshot(val user: VerifiedAccessToken, val bearer: String, val version: Long)
}

class AccountDetails(val id: UUID, val email: String, val twoFactorEnabled: Boolean)
