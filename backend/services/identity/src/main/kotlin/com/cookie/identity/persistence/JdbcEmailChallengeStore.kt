package com.cookie.identity.persistence

import com.cookie.identity.application.EmailChallenge
import com.cookie.identity.application.EmailPurpose
import com.cookie.identity.application.EmailReceipt
import com.cookie.identity.application.InvalidActionTokenException
import com.cookie.identity.application.ports.EmailChallengeStore
import com.cookie.identity.domain.CanonicalEmail
import com.cookie.identity.domain.LocaleTag
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Repository
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Instant
import java.util.UUID

@Repository
class JdbcEmailChallengeStore(private val jdbc: JdbcTemplate) : EmailChallengeStore {
    override fun version(accountId: UUID): Long {
        requireActiveTransaction("Read locked credential generation")
        return requireNotNull(jdbc.queryForObject(
            "SELECT credential_version FROM email_credentials WHERE account_id = ?",
            Long::class.java, accountId,
        ))
    }

    override fun issue(challenge: EmailChallenge) {
        requireActiveTransaction("Issue email code")
        requireSingleRow(
            "Issue email code",
            jdbc.update(
                """
                INSERT INTO identity_email_challenges
                    (id, purpose, email, locale, account_id, credential_version, code_verifier, issued_at, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
                challenge.receipt.id, challenge.purpose.name, challenge.email.value, challenge.locale?.value,
                challenge.owner, challenge.version, challenge.verifier,
                challenge.issuedAt.asJdbcTimestamp(), challenge.receipt.expiresAt.asJdbcTimestamp(),
            ),
        )
    }

    override fun claimAttempt(id: UUID, purpose: EmailPurpose, changeOwner: UUID?): EmailChallenge? {
        require((purpose == EmailPurpose.CHANGE) == (changeOwner != null))
        check(!TransactionSynchronizationManager.isActualTransactionActive()) { "Email guesses must commit independently" }
        return jdbc.query(
            """
            UPDATE identity_email_challenges SET attempts = attempts + 1
            WHERE id = ? AND purpose = ? AND attempts < 5
              AND (purpose <> 'CHANGE' OR account_id = ?)
              AND issued_at <= clock_timestamp() AND expires_at > clock_timestamp()
            RETURNING email, locale, account_id, credential_version, code_verifier, issued_at, expires_at
            """.trimIndent(),
            { result, _ ->
                EmailChallenge(
                    receipt = EmailReceipt(id, result.getTimestamp("expires_at").toInstant()),
                    purpose = purpose,
                    email = CanonicalEmail.reconstitute(result.getString("email")),
                    locale = result.getString("locale")?.let(LocaleTag::reconstitute),
                    owner = result.getObject("account_id", UUID::class.java),
                    version = result.getLong("credential_version").takeUnless { result.wasNull() },
                    verifier = result.getString("code_verifier"),
                    issuedAt = result.getTimestamp("issued_at").toInstant(),
                )
            },
            id, purpose.name, changeOwner,
        ).singleOrNull()
    }

    override fun lockForCompletion(challenge: EmailChallenge) {
        requireActiveTransaction("Consume email code")
        // The INSERT trigger consumes every signup code for the claimed address.
        // For account-bound actions, a rollback restores the code but not the guess.
        val condition = """
            WHERE id = ? AND purpose = ? AND code_verifier = ?
              AND issued_at <= clock_timestamp() AND expires_at > clock_timestamp()
        """.trimIndent()
        val bound = arrayOf<Any>(challenge.receipt.id, challenge.purpose.name, challenge.verifier)
        val valid = when (challenge.purpose) {
            EmailPurpose.SIGNUP -> jdbc.query(
                "SELECT id FROM identity_email_challenges $condition FOR UPDATE",
                { result, _ -> result.getObject("id", UUID::class.java) }, *bound,
            ).size == 1
            else -> jdbc.update("DELETE FROM identity_email_challenges $condition", *bound) == 1
        }
        if (!valid) throw InvalidActionTokenException()
    }

    override fun replaceCredential(challenge: EmailChallenge, passwordHash: String?) {
        requireActiveTransaction("Replace credential")
        check(challenge.purpose != EmailPurpose.SIGNUP && (challenge.purpose == EmailPurpose.RESET) == (passwordHash != null))
        val success = jdbc.queryForObject(
            "SELECT identity_replace_credential(?, ?, ?, ?)",
            Boolean::class.java, challenge.owner, challenge.version, passwordHash,
            challenge.email.value.takeIf { challenge.purpose == EmailPurpose.CHANGE },
        )
        if (success != true) throw InvalidActionTokenException()
    }

    override fun abandonLegacyAttempts(email: CanonicalEmail, now: Instant) {
        requireActiveTransaction("Scrub pending registrations")
        jdbc.update(
            """
            UPDATE registration_attempts SET abandoned_at = ?, pending_password_hash = NULL, locale = NULL
            WHERE email = ? AND completed_at IS NULL AND abandoned_at IS NULL AND created_at <= ?
            """.trimIndent(),
            now.asJdbcTimestamp(), email.value, now.asJdbcTimestamp(),
        )
    }

    @Scheduled(fixedDelayString = "\${cookie.identity.retention.poll-delay:PT1M}")
    fun removeExpired() {
        jdbc.update(
            """
            DELETE FROM identity_email_challenges WHERE id IN (
                SELECT id FROM identity_email_challenges WHERE expires_at <= statement_timestamp()
                ORDER BY expires_at, id FOR UPDATE SKIP LOCKED LIMIT 500
            )
            """.trimIndent(),
        )
    }
}
