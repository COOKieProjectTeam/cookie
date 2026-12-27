package com.cookie.identity.owners

import com.cookie.identity.application.InvalidCredentialsException
import com.cookie.identity.application.InvalidRequestException
import com.cookie.identity.application.RateLimitExceededException
import com.cookie.identity.application.ports.PasswordHashing
import com.cookie.identity.application.ports.RateLimitRepository
import com.cookie.identity.application.ports.RateLimitScopeHasher
import com.cookie.identity.application.ports.SecondFactorRequiredException
import com.cookie.identity.application.ports.TransactionRunner
import com.cookie.identity.domain.PasswordPolicy
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Base64
import java.util.UUID

internal class OwnerSetup(val id: UUID, val uri: String, val deadline: OffsetDateTime)
internal class CheckedOwner(val id: UUID, val deadline: OffsetDateTime)
internal class SignedInOwner(val id: UUID, val token: String, val deadline: OffsetDateTime)

/** Every state transition and its audit row share a transaction and an owner lock.
 * Credential derivation, Argon2 checks and IP throttling run outside that lock. */
@Service
internal class OwnerAuthentication(
    private val db: JdbcTemplate,
    private val transactions: TransactionRunner,
    private val access: OwnerAccess,
    private val passwords: PasswordPolicy,
    private val hashing: PasswordHashing,
    private val random: SecureRandom,
    private val limits: RateLimitRepository,
    private val scopes: RateLimitScopeHasher,
) {
    fun start(validUntil: Instant, secret: String, password: String, ip: String): OwnerSetup {
        limit("setup-ip", ip, 20)
        val digest = digest(secret)
        val normalized = passwords.prepareForRegistration(password).value
        val owner = db.query(
            """SELECT id, login FROM admin_owners
               WHERE enabled AND invitation_hash = ? AND deadline > clock_timestamp()""",
            { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getString(2) }, digest,
        ).singleOrNull() ?: throw InvalidCredentialsException()
        val hash = hashing.encode(normalized)
        val pending = access.factors.issue(owner.first)
        val id = UUID.randomUUID()
        return transactions.required {
            lock(owner.first, validUntil)
            val deadline = db.query(
                """UPDATE admin_owners SET invitation_hash = NULL, activation_id = ?,
                       password_hash = ?, encrypted_seed = ?, deadline = clock_timestamp() + interval '10 minutes'
                   WHERE id = ? AND enabled AND invitation_hash = ? AND deadline > clock_timestamp()
                   RETURNING deadline""",
                { rs, _ -> rs.getObject(1, OffsetDateTime::class.java) },
                id, hash, pending.encryptedSeed, owner.first, digest,
            ).singleOrNull() ?: throw InvalidCredentialsException()
            audit(owner.first, "start")
            val uri = "otpauth://totp/Ritoma%20Admin:${owner.second}?secret=${pending.secret}" +
                "&issuer=Ritoma%20Admin&algorithm=SHA1&digits=6&period=30"
            OwnerSetup(id, uri, deadline)
        }
    }

    fun confirm(validUntil: Instant, activation: UUID, code: String, ip: String) {
        limit("confirm-ip", ip, 30)
        limit("confirm", activation.toString(), 5)
        val accepted = transactions.required {
            val owner = db.query(
                "SELECT id, encrypted_seed FROM admin_owners WHERE enabled AND activation_id = ? FOR UPDATE",
                { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getBytes(2) }, activation,
            ).singleOrNull() ?: return@required false
            val step = verifyCode(owner.first, owner.second, code, now(validUntil), -1)
            val changed = step != null && db.update(
                """UPDATE admin_owners SET activation_id = NULL, deadline = NULL, last_step = ?
                   WHERE id = ? AND deadline > clock_timestamp()""", step, owner.first,
            ) == 1
            audit(owner.first, if (changed) "confirm" else "confirm_denied")
            changed
        }
        if (!accepted) throw InvalidCredentialsException()
    }

    fun login(validUntil: Instant, login: String, password: String, code: String, ip: String): SignedInOwner {
        limit("login-ip", ip, 40)
        if (!LOGIN.matches(login)) throw InvalidRequestException()
        limit("login", login, 10)
        val normalized = passwords.prepareForAuthentication(password).value
        val snapshot = db.query(
            "SELECT id, password_hash FROM admin_owners WHERE login = ? AND enabled AND last_step IS NOT NULL",
            { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getString(2) }, login,
        ).singleOrNull()
        val valid = hashing.matches(normalized, snapshot?.second ?: hashing.dummyHash)
        if (snapshot == null) throw InvalidCredentialsException()
        val (id, hash) = snapshot
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
        val session = transactions.required {
            val current = db.query(
                """SELECT encrypted_seed, last_step FROM admin_owners
                   WHERE id = ? AND enabled AND last_step IS NOT NULL AND password_hash = ? FOR UPDATE""",
                { rs, _ -> rs.getBytes(1) to rs.getLong(2) }, id, hash,
            ).singleOrNull() ?: throw InvalidCredentialsException()
            val now = now(validUntil)
            val step = if (valid) verifyCode(id, current.first, code, now, current.second) else null
            if (step == null) {
                audit(id, "login_denied")
                return@required Result.failure<SignedInOwner>(InvalidCredentialsException())
            }
            db.update("UPDATE admin_owners SET last_step = ? WHERE id = ?", step, id)
            db.update("DELETE FROM admin_owner_sessions WHERE owner_id = ? AND expires_at <= clock_timestamp()", id)
            val deadline = db.queryForObject(
                """INSERT INTO admin_owner_sessions(owner_id, token_hash, expires_at)
                   VALUES (?, ?, clock_timestamp() + interval '8 hours') RETURNING expires_at""",
                OffsetDateTime::class.java, id, digest(token),
            )!!
            audit(id, "login")
            Result.success(SignedInOwner(id, token, deadline))
        }
        return session.getOrThrow()
    }

    fun check(validUntil: Instant, token: String): CheckedOwner = transactions.required {
        val hash = digest(token)
        val id = ownerFor(hash) ?: throw InvalidCredentialsException()
        lock(id, validUntil)
        val deadline = db.query(
            """SELECT s.expires_at FROM admin_owner_sessions s JOIN admin_owners o ON o.id = s.owner_id
               WHERE o.enabled AND o.last_step IS NOT NULL AND s.owner_id = ? AND s.token_hash = ?
                     AND s.expires_at > clock_timestamp()""",
            { rs, _ -> rs.getObject(1, OffsetDateTime::class.java) }, id, hash,
        ).singleOrNull() ?: throw InvalidCredentialsException()
        CheckedOwner(id, deadline)
    }

    fun logout(validUntil: Instant, token: String) {
        val hash = digest(token)
        transactions.requiredUnit {
            val owner = ownerFor(hash) ?: return@requiredUnit
            lock(owner, validUntil)
            if (db.update("DELETE FROM admin_owner_sessions WHERE owner_id = ? AND token_hash = ?", owner, hash) == 1) {
                audit(owner, "logout")
            }
        }
    }

    private fun ownerFor(hash: ByteArray): UUID? = db.query(
        "SELECT owner_id FROM admin_owner_sessions WHERE token_hash = ?",
        { rs, _ -> rs.getObject(1, UUID::class.java) }, hash,
    ).singleOrNull()

    private fun lock(owner: UUID, validUntil: Instant) {
        db.queryForObject("SELECT id FROM admin_owners WHERE id = ? FOR UPDATE", UUID::class.java, owner)
        now(validUntil)
    }

    private fun now(validUntil: Instant): Instant {
        val timestamp = db.queryForObject("SELECT clock_timestamp()", OffsetDateTime::class.java)!!.toInstant()
        if (timestamp >= validUntil) throw OwnerAccessDenied()
        return timestamp
    }

    private fun verifyCode(id: UUID, seed: ByteArray, code: String, now: Instant, after: Long): Long? =
        try {
            access.factors.verifyStep(id, seed, code, now, after)
        } catch (_: SecondFactorRequiredException) {
            null
        }

    private fun limit(scope: String, value: String, max: Int) {
        val window = limits.consume("owner:$scope:" + scopes.hash(scope, value), Duration.ofMinutes(15))
        if (window.attemptCount > max) throw RateLimitExceededException(window.retryAfterSeconds)
    }

    private fun audit(owner: UUID, action: String) {
        db.update("INSERT INTO admin_owner_audit(owner_id, action) VALUES (?, ?)", owner, action)
    }

    private fun digest(raw: String): ByteArray {
        if (!TOKEN.matches(raw)) throw InvalidCredentialsException()
        return MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.US_ASCII))
    }

    private companion object {
        val LOGIN = Regex("[a-z][a-z0-9._-]{2,63}")
        val TOKEN = Regex("[A-Za-z0-9_-]{43}")
    }
}
