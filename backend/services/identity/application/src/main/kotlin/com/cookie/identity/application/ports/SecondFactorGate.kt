package com.cookie.identity.application.ports

import com.cookie.identity.domain.IdentityException
import java.time.Instant
import java.util.UUID

/** Call only under the account lock, after the primary proof succeeds. */
interface SecondFactorGate {
    fun isEnabled(accountId: UUID): Boolean

    /** Consumes one TOTP step or recovery code in the surrounding transaction when enabled. */
    fun requireValid(accountId: UUID, code: String?, now: Instant)
}

class SecondFactorRequiredException : IdentityException("Second factor required")

class PendingAuthenticator(val encryptedSeed: ByteArray, val secret: String)
class EnrolledAuthenticator(val encryptedSeed: ByteArray, val lastAcceptedStep: Long)

interface AuthenticatorSecrets {
    fun issue(accountId: UUID): PendingAuthenticator
    fun verifyStep(accountId: UUID, encrypted: ByteArray, code: String, now: Instant, after: Long): Long
    fun newRecoveryCode(): String
    fun recoveryVerifier(code: String): ByteArray
}

interface SecondFactorStore {
    fun enabled(accountId: UUID): Boolean
    fun active(accountId: UUID): EnrolledAuthenticator?
    fun start(accountId: UUID, sessionId: UUID, encrypted: ByteArray, expiresAt: Instant)
    fun pending(accountId: UUID, sessionId: UUID, now: Instant): ByteArray?
    fun activate(accountId: UUID, sessionId: UUID, step: Long, now: Instant)
    fun consumeStep(accountId: UUID, step: Long)
    fun consumeRecoveryCode(accountId: UUID, verifier: ByteArray): Boolean
    fun replaceRecoveryCodes(accountId: UUID, verifiers: List<ByteArray>)
    fun remove(accountId: UUID)
}
