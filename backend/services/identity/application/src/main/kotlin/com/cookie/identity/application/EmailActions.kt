package com.cookie.identity.application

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
import com.cookie.identity.domain.Account
import com.cookie.identity.domain.AccountStatus
import com.cookie.identity.domain.CanonicalEmail
import com.cookie.identity.domain.LocaleTag
import com.cookie.identity.domain.PasswordAuthenticationResult
import com.cookie.identity.domain.PasswordPolicy
import com.cookie.identity.domain.RussianEmailAdmissionPolicy
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID

enum class EmailPurpose { SIGNUP, RESET, CHANGE }

data class EmailReceipt(val id: UUID, val expiresAt: Instant)

class EmailChallenge(
    val receipt: EmailReceipt,
    val purpose: EmailPurpose,
    val email: CanonicalEmail,
    val locale: LocaleTag?,
    val owner: UUID?,
    val version: Long?,
    val verifier: String,
    val issuedAt: Instant,
)

class EmailCodes(private val random: SecureRandom, private val hasher: RateLimitScopeHasher) {
    fun generate(): String = random.nextInt(1_000_000).toString().padStart(CODE_LENGTH, '0')

    fun verifier(id: UUID, purpose: EmailPurpose, code: String): String =
        hasher.hash("email-code", "$purpose:$id:$code")

    fun matches(challenge: EmailChallenge, code: String): Boolean =
        code.length == CODE_LENGTH && code.all { it in '0'..'9' } && MessageDigest.isEqual(
            challenge.verifier.toByteArray(),
            verifier(challenge.receipt.id, challenge.purpose, code).toByteArray(),
        )

    private companion object {
        const val CODE_LENGTH = 6
    }
}

/**
 * The receipt is deliberately public. Only a separate, purpose-bound proof
 * delivered to the mailbox authorizes password creation or replacement.
 */
class EmailActions(
    private val accounts: AccountRepository,
    private val challenges: EmailChallengeStore,
    private val families: RefreshFamilyRepository,
    private val transactions: TransactionRunner,
    private val events: IdentityEventRecorder,
    private val mail: EmailActionMail,
    private val notices: AccountNotices,
    private val codes: EmailCodes,
    private val ids: IdGenerator,
    private val clock: CurrentTimeProvider,
    private val limits: IdentityRateLimiter,
    private val admission: RussianEmailAdmissionPolicy,
    private val passwords: PasswordPolicy,
    private val hashes: PasswordHashing,
    private val requireActive: (String) -> UUID,
    private val secondFactors: SecondFactorGate,
) {
    fun request(purpose: EmailPurpose, rawEmail: String, rawLocale: String?, ip: String): EmailReceipt {
        require(purpose != EmailPurpose.CHANGE)
        limits.emailActionIp(ip)
        val email = CanonicalEmail.parse(rawEmail)
        val locale = LocaleTag.parseOrNull(rawLocale)
        if (purpose == EmailPurpose.SIGNUP) admission.validate(email)
        limits.emailActionRecipient(purpose, email.value)
        return transactions.required {
            accounts.lockRegistration(email)
            val owner = accounts.findByEmailForUpdate(email)
            val eligible = if (purpose == EmailPurpose.SIGNUP) owner == null else owner?.status == AccountStatus.ACTIVE
            issue(purpose, email, locale, eligible, owner?.id)
        }
    }

    fun requestChange(
        token: String,
        rawEmail: String,
        rawLocale: String?,
        currentPassword: String,
        secondFactor: String?,
        ip: String,
    ): EmailReceipt {
        limits.emailActionIp(ip)
        val email = CanonicalEmail.parse(rawEmail)
        val locale = LocaleTag.parseOrNull(rawLocale)
        admission.validate(email)
        // Release the session locks before spending owner quota or hashing. The final
        // transaction still takes the address lock first, then rechecks the live session.
        val ownerId = transactions.required { requireActive(token) }
        limits.emailActionOwner(ownerId.toString())
        val observed = accounts.findById(ownerId) ?: throw InvalidAccessTokenException()
        val password = passwords.prepareForAuthentication(currentPassword)
        val matches = hashes.matches(password.value, observed.passwordHash)
        // Charge the recipient after both checks. A failed password or TOTP
        // should not prevent the owner correcting it for another minute.
        return transactions.required {
            accounts.lockRegistration(email)
            if (requireActive(token) != ownerId) throw InvalidAccessTokenException()
            val owner = accounts.findByIdForUpdate(ownerId) ?: throw InvalidAccessTokenException()
            val now = clock.now()
            if (owner.email != observed.email || owner.passwordHash != observed.passwordHash ||
                owner.authenticatePassword(matches, now) != PasswordAuthenticationResult.AUTHENTICATED
            ) throw InvalidCredentialsException()
            secondFactors.requireValid(ownerId, secondFactor, now)
            limits.emailActionRecipient(EmailPurpose.CHANGE, email.value)
            issue(EmailPurpose.CHANGE, email, locale, accounts.findByEmail(email) == null, ownerId)
        }
    }

    private fun issue(
        purpose: EmailPurpose,
        email: CanonicalEmail,
        locale: LocaleTag?,
        eligible: Boolean,
        ownerId: UUID?,
    ): EmailReceipt {
        val now = clock.now()
        val receipt = EmailReceipt(ids.next(), now.plusSeconds(900))
        if (eligible) {
            val code = codes.generate()
            val challenge = EmailChallenge(
                receipt, purpose, email, locale, ownerId, ownerId?.let(challenges::version),
                codes.verifier(receipt.id, purpose, code), now,
            )
            challenges.issue(challenge)
            mail.sendCode(challenge, code)
        }
        return receipt
    }

    fun completeSignup(id: UUID, code: String, newPassword: String, ip: String) {
        val challenge = prove(id, code, EmailPurpose.SIGNUP, ip)
        val hash = hashes.encode(passwords.prepareForRegistration(newPassword).value)
        transactions.requiredUnit {
            accounts.lockRegistration(challenge.email)
            if (accounts.findByEmail(challenge.email) != null) throw InvalidActionTokenException()
            challenges.lockForCompletion(challenge)
            val now = clock.now()
            val registration = Account.register(ids.next(), challenge.email, hash, now)
            accounts.add(registration.account)
            challenges.abandonLegacyAttempts(challenge.email, now)
            events.accountActivated(registration.event.copy(locale = challenge.locale))
        }
    }

    fun completeReset(id: UUID, code: String, newPassword: String, secondFactor: String?, ip: String) {
        val challenge = prove(id, code, EmailPurpose.RESET, ip)
        val hash = hashes.encode(passwords.prepareForRegistration(newPassword).value)
        transactions.requiredUnit {
            val account = lockOwner(challenge)
            if (account.email != challenge.email) throw InvalidActionTokenException()
            challenges.lockForCompletion(challenge)
            val now = clock.now()
            secondFactors.requireValid(account.id, secondFactor, now)
            challenges.replaceCredential(challenge, hash)
            families.revokeAllForAccount(account.id, now)
            notices.passwordChanged(account.email, now)
        }
    }

    fun completeChange(token: String, id: UUID, code: String, ip: String) {
        val challenge = prove(id, code, EmailPurpose.CHANGE, ip, token)
        transactions.requiredUnit {
            accounts.lockRegistration(challenge.email)
            if (requireActive(token) != challenge.owner) throw InvalidActionTokenException()
            val account = lockOwner(challenge)
            if (accounts.findByEmail(challenge.email) != null) throw InvalidActionTokenException()
            challenges.lockForCompletion(challenge)
            val now = clock.now()
            challenges.replaceCredential(challenge, null)
            challenges.abandonLegacyAttempts(challenge.email, now)
            families.revokeAllForAccount(account.id, now)
            mail.emailChanged(account.id, account.email, now)
        }
    }

    private fun lockOwner(challenge: EmailChallenge): Account =
        accounts.findByIdForUpdate(requireNotNull(challenge.owner))?.takeIf {
            it.status == AccountStatus.ACTIVE && challenges.version(it.id) == challenge.version
        } ?: throw InvalidActionTokenException()

    private fun prove(id: UUID, code: String, purpose: EmailPurpose, ip: String, token: String? = null): EmailChallenge {
        limits.confirmIp(ip)
        // Do not spend the owner's last guess on a different account or on an
        // expired session awaiting refresh. Recheck under lock at completion.
        val changeOwner = if (purpose == EmailPurpose.CHANGE) {
            transactions.required { requireActive(requireNotNull(token)) }
        } else null
        // Reserve a guess in a standalone statement. Any subsequent exception,
        // including a failed factor check, must leave this attempt charged.
        val challenge = challenges.claimAttempt(id, purpose, changeOwner) ?: throw InvalidActionTokenException()
        if (!codes.matches(challenge, code)) throw InvalidActionTokenException()
        return challenge
    }
}
