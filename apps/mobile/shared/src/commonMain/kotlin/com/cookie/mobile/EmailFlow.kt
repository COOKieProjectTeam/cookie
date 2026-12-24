package com.cookie.mobile

import com.cookie.mobile.generated.api.AuthApi
import com.cookie.mobile.generated.api.EmailActionsApi
import com.cookie.mobile.generated.model.EmailChallengeReceipt
import com.cookie.mobile.generated.model.EmailChallengeStart
import com.cookie.mobile.generated.model.EmailChangeCompletion
import com.cookie.mobile.generated.model.EmailChangeStart
import com.cookie.mobile.generated.model.EmailSignupCompletion
import com.cookie.mobile.generated.model.EmailVerificationConfirmRequest
import com.cookie.mobile.generated.model.PasswordResetCompletion
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

enum class EmailPurpose { SIGNUP, RESET, CHANGE }

/** Persist only the receipt. The user can type the code after a restart. */
class PendingEmail(val purpose: EmailPurpose, val challengeId: Uuid, val expiresAt: Instant) {
    fun verification(code: String): EmailVerification? =
        if (expiresAt > Clock.System.now()) verificationFor(purpose, challengeId, code) else null

    override fun toString() = "PendingEmail([redacted])"
}

/** Supply platform secure storage scoped to the current account for CHANGE. */
interface SecureEmailStore {
    suspend fun load(purpose: EmailPurpose): PendingEmail?
    suspend fun save(receipt: PendingEmail)

    /** Atomically remove only this ID so an older link cannot clear a newer request. */
    suspend fun remove(purpose: EmailPurpose, challengeId: Uuid)

    /** Retain legacy proofs only through the original attempt lifetime. */
    suspend fun legacyProof(attemptId: Uuid): String?
    suspend fun removeLegacyProof(attemptId: Uuid)
}

/** Signup and reset also accept links. An address change needs a code entered against a pending receipt. */
sealed class EmailVerification {
    class Signup internal constructor(internal val id: Uuid, internal val code: String) : EmailVerification()
    class Reset internal constructor(internal val id: Uuid, internal val code: String) : EmailVerification()
    class Change internal constructor(internal val id: Uuid, internal val code: String) : EmailVerification()
    class Legacy internal constructor(internal val attemptId: Uuid, internal val token: String) : EmailVerification()

    final override fun toString() = "EmailVerification([redacted])"
}

private val emailCode = Regex("[0-9]{6}")

private fun verificationFor(purpose: EmailPurpose, id: Uuid, code: String): EmailVerification? {
    if (!emailCode.matches(code)) return null
    return when (purpose) {
        EmailPurpose.SIGNUP -> EmailVerification.Signup(id, code)
        EmailPurpose.RESET -> EmailVerification.Reset(id, code)
        EmailPurpose.CHANGE -> EmailVerification.Change(id, code)
    }
}

// 32 bytes encoded as unpadded canonical base64url.
private val legacySecret = Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
private val emailAction = Regex("action=(signup|reset)&challengeId=([0-9a-f-]{36})&code=(${emailCode.pattern})")

/** Only parse a fragment from a trusted source. Accept precisely the forms emitted by Notification. */
fun parseEmailFragment(fragment: String): EmailVerification? {
    if (fragment.length > 128) return null
    val value = fragment.removePrefix("#")
    if (value.startsWith("token=")) {
        val token = value.removePrefix("token=")
        val fields = token.split('.')
        if (fields.size != 4 || fields[0] != "v1e" || !legacySecret.matches(fields[3])) return null
        val attempt = Uuid.parseHexDashOrNull(fields[1]) ?: return null
        val tokenId = Uuid.parseHexDashOrNull(fields[2]) ?: return null
        if (fields[1] != attempt.toString() || fields[2] != tokenId.toString()) return null
        return EmailVerification.Legacy(attempt, token)
    }
    val match = emailAction.matchEntire(value) ?: return null
    val id = Uuid.parseHexDashOrNull(match.groupValues[2]) ?: return null
    return verificationFor(EmailPurpose.valueOf(match.groupValues[1].uppercase()), id, match.groupValues[3])
}

/** Pin the exact HTTPS host and path from application configuration before reading any secret. */
fun parseEmailLink(url: String, trustedBase: String): EmailVerification? {
    if (!trustedBase.matches(Regex("https://[a-zA-Z0-9.-]+(:[0-9]{1,5})?(/[a-zA-Z0-9._/-]*)?"))) return null
    if (!url.startsWith("$trustedBase#") || url.length - trustedBase.length > 128) return null
    return parseEmailFragment(url.substring(trustedBase.length))
}

/**
 * Supply unauthenticated generated clients with redirects and request logging disabled.
 * Email changes use a separate client for the current authenticated session. Clear
 * revoked local sessions after successful password reset or address change.
 */
class EmailFlow(
    private val actions: EmailActionsApi,
    private val legacy: AuthApi,
    private val store: SecureEmailStore,
) {
    private val starts = Mutex()

    suspend fun startSignup(email: String, locale: String? = null): PendingEmail = start(EmailPurpose.SIGNUP) {
        actions.startEmailSignup(EmailChallengeStart(email, locale)).authBody()
    }

    suspend fun startPasswordReset(email: String, locale: String? = null): PendingEmail = start(EmailPurpose.RESET) {
        actions.startPasswordReset(EmailChallengeStart(email, locale)).authBody()
    }

    suspend fun startEmailChange(
        authenticated: EmailActionsApi,
        email: String,
        currentPassword: String,
        secondFactor: String? = null,
        locale: String? = null,
    ): PendingEmail = start(EmailPurpose.CHANGE) {
        authenticated.startEmailChange(EmailChangeStart(email, currentPassword, secondFactor, locale)).authBody()
    }

    private suspend fun start(purpose: EmailPurpose, request: suspend () -> EmailChallengeReceipt) = authCall {
        starts.withLock {
            val result = request()
            val id = Uuid.parseHexDashOrNull(result.challengeId) ?: throw AuthFailure(0)
            if (result.expiresAt <= Clock.System.now()) throw AuthFailure(0)
            val receipt = PendingEmail(purpose, id, result.expiresAt)
            store.save(receipt)
            receipt
        }
    }

    suspend fun restore(purpose: EmailPurpose): PendingEmail? = authCall {
        val pending = store.load(purpose) ?: return@authCall null
        if (pending.purpose != purpose) throw AuthFailure(0)
        if (pending.expiresAt > Clock.System.now()) return@authCall pending
        store.remove(purpose, pending.challengeId)
        null
    }

    suspend fun completeSignup(input: EmailVerification.Signup, newPassword: String) = authCall {
        actions.completeEmailSignup(EmailSignupCompletion(input.id.toString(), input.code, newPassword)).requireSuccess()
        store.remove(EmailPurpose.SIGNUP, input.id)
    }

    suspend fun completePasswordReset(
        input: EmailVerification.Reset,
        newPassword: String,
        secondFactor: String? = null,
    ) = authCall {
        val body = PasswordResetCompletion(input.id.toString(), input.code, newPassword, secondFactor)
        actions.completePasswordReset(body).requireSuccess()
        store.remove(EmailPurpose.RESET, input.id)
    }

    suspend fun completeEmailChange(authenticated: EmailActionsApi, input: EmailVerification.Change) = authCall {
        authenticated.completeEmailChange(EmailChangeCompletion(input.id.toString(), input.code)).requireSuccess()
        store.remove(EmailPurpose.CHANGE, input.id)
    }

    suspend fun confirmLegacy(input: EmailVerification.Legacy) = authCall {
        val proof = store.legacyProof(input.attemptId)?.takeIf(legacySecret::matches)
            ?: throw AuthFailure(400, code = "LEGACY_PROOF_REQUIRED")
        legacy.confirmEmail(EmailVerificationConfirmRequest(input.token, proof)).requireSuccess()
        store.removeLegacyProof(input.attemptId)
    }
}
