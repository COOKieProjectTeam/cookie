package com.cookie.identity.application

import com.cookie.identity.application.ports.AccessTokenVerifier
import com.cookie.identity.application.ports.AccountNotices
import com.cookie.identity.application.ports.AccountRepository
import com.cookie.identity.application.ports.AuthenticatorSecrets
import com.cookie.identity.application.ports.CurrentTimeProvider
import com.cookie.identity.application.ports.PasswordHashing
import com.cookie.identity.application.ports.SecondFactorGate
import com.cookie.identity.application.ports.SecondFactorRequiredException
import com.cookie.identity.application.ports.SecondFactorStore
import com.cookie.identity.application.ports.TransactionRunner
import com.cookie.identity.domain.PasswordPolicy
import java.time.Duration
import java.time.Instant
import java.util.UUID

class FactorAuthentication(val accessToken: String, val currentPassword: String, val ip: String)
class FactorSetup(val secret: String, val provisioningUri: String, val expiresAt: Instant)

class SecondFactorHandler(
    private val store: SecondFactorStore,
    private val secrets: AuthenticatorSecrets,
    private val accounts: AccountRepository,
    private val tokens: AccessTokenVerifier,
    private val requireSession: (String) -> VerifiedAccessToken,
    private val passwordPolicy: PasswordPolicy,
    private val passwordHashing: PasswordHashing,
    private val rateLimiter: IdentityRateLimiter,
    private val clock: CurrentTimeProvider,
    private val transactions: TransactionRunner,
    private val notices: AccountNotices,
) : SecondFactorGate {
    override fun isEnabled(accountId: UUID): Boolean = store.enabled(accountId)

    override fun requireValid(accountId: UUID, code: String?, now: Instant) {
        val active = store.active(accountId) ?: return
        if (code == null) throw SecondFactorRequiredException()
        if (RECOVERY_CODE.matches(code)) {
            if (!store.consumeRecoveryCode(accountId, secrets.recoveryVerifier(code))) {
                throw SecondFactorRequiredException()
            }
        } else {
            val step = secrets.verifyStep(accountId, active.encryptedSeed, code, now, active.lastAcceptedStep)
            store.consumeStep(accountId, step)
        }
    }

    fun setup(auth: FactorAuthentication): FactorSetup = manage(auth, notify = false) { id, sid, now ->
        if (isEnabled(id)) throw InvalidRequestException()
        val pending = secrets.issue(id)
        val expiry = now.plus(SETUP_TTL)
        store.start(id, sid, pending.encryptedSeed, expiry)
        val label = "Ritoma:Account-${id.toString().takeLast(8)}"
        val uri = "otpauth://totp/$label?secret=${pending.secret}&issuer=Ritoma&algorithm=SHA1&digits=6&period=30"
        FactorSetup(pending.secret, uri, expiry)
    }

    fun confirm(auth: FactorAuthentication, code: String): List<String> = manage(auth) { id, sid, now ->
        val pending = store.pending(id, sid, now) ?: throw SecondFactorRequiredException()
        val step = secrets.verifyStep(id, pending, code, now, after = -1)
        store.activate(id, sid, step, now)
        replaceCodes(id)
    }

    fun rotate(auth: FactorAuthentication, code: String): List<String> = manage(auth) { id, _, now ->
        if (!isEnabled(id)) throw InvalidRequestException()
        requireValid(id, code, now)
        replaceCodes(id)
    }

    fun disable(auth: FactorAuthentication, code: String) = manage(auth) { id, _, now ->
        if (!isEnabled(id)) throw InvalidRequestException()
        requireValid(id, code, now)
        store.remove(id)
    }

    private fun replaceCodes(id: UUID): List<String> {
        val codes = List(10) { secrets.newRecoveryCode() }
        store.replaceRecoveryCodes(id, codes.map(secrets::recoveryVerifier))
        return codes
    }

    private fun <T : Any> manage(
        auth: FactorAuthentication,
        notify: Boolean = true,
        action: (UUID, UUID, Instant) -> T,
    ): T {
        // Charge before opening the transaction so a rejected proof cannot roll back its budget.
        rateLimiter.factorManagementIp(auth.ip)
        val owner = tokens.verify(auth.accessToken, clock.now()).accountId
        rateLimiter.factorManagementAccount(owner.toString())
        val observed = accounts.findById(owner) ?: throw InvalidAccessTokenException()
        val password = passwordPolicy.prepareForAuthentication(auth.currentPassword)
        if (!passwordHashing.matches(password.value, observed.passwordHash)) throw InvalidCredentialsException()
        return transactions.required {
            // Validate the session again after password hashing and take the account lock before any factor lock.
            val session = requireSession(auth.accessToken)
            val sid = session.sid ?: throw InvalidAccessTokenException()
            val current = accounts.findById(owner) ?: throw InvalidAccessTokenException()
            val now = clock.now()
            if (session.accountId != owner || observed.email != current.email ||
                observed.passwordHash != current.passwordHash || current.lockedUntil?.isAfter(now) == true
            ) throw InvalidCredentialsException()
            val result = action(owner, sid, now)
            if (notify) notices.factorChanged(current.email, now)
            result
        }
    }

    private companion object {
        val RECOVERY_CODE = Regex("[0-9A-Fa-f]{32}")
        val SETUP_TTL: Duration = Duration.ofMinutes(10)
    }
}
