package com.cookie.identity.persistence

import com.cookie.identity.application.ports.EnrolledAuthenticator
import com.cookie.identity.application.ports.SecondFactorStore
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Repository
import java.time.Instant
import java.util.UUID

/** Writers hold the accounts row first, including when there is no authenticator row yet. */
@Repository
class JdbcSecondFactorStore(private val jdbc: JdbcTemplate) : SecondFactorStore {
    override fun enabled(accountId: UUID): Boolean = jdbc.queryForObject(
        """SELECT EXISTS(SELECT 1 FROM account_second_factors
            WHERE account_id = ? AND last_accepted_step IS NOT NULL)""",
        Boolean::class.java, accountId,
    ) == true

    override fun active(accountId: UUID): EnrolledAuthenticator? {
        requireActiveTransaction("Validate second factor")
        return jdbc.query(
            """SELECT encrypted_seed, last_accepted_step FROM account_second_factors
                WHERE account_id = ? AND last_accepted_step IS NOT NULL FOR UPDATE""",
            { row, _ -> EnrolledAuthenticator(row.getBytes(1), row.getLong(2)) }, accountId,
        ).singleOrNull()
    }

    override fun start(accountId: UUID, sessionId: UUID, encrypted: ByteArray, expiresAt: Instant) {
        requireActiveTransaction("Start second-factor setup")
        jdbc.update("DELETE FROM account_second_factors WHERE account_id = ? AND expires_at IS NOT NULL", accountId)
        requireSingleRow(
            "Start second-factor setup",
            jdbc.update(
                """INSERT INTO account_second_factors(account_id, setup_session_id, encrypted_seed, expires_at)
                    VALUES (?, ?, ?, ?)""",
                accountId, sessionId, encrypted, expiresAt.asJdbcTimestamp(),
            ),
        )
    }

    override fun pending(accountId: UUID, sessionId: UUID, now: Instant): ByteArray? {
        requireActiveTransaction("Confirm second-factor setup")
        return jdbc.query(
            """SELECT encrypted_seed FROM account_second_factors
                WHERE account_id = ? AND setup_session_id = ? AND expires_at > ? FOR UPDATE""",
            { row, _ -> row.getBytes(1) }, accountId, sessionId, now.asJdbcTimestamp(),
        ).singleOrNull()
    }

    override fun activate(accountId: UUID, sessionId: UUID, step: Long, now: Instant) {
        requireActiveTransaction("Activate second factor")
        requireSingleRow(
            "Activate second factor",
            jdbc.update(
                """UPDATE account_second_factors SET last_accepted_step = ?, setup_session_id = NULL, expires_at = NULL
                    WHERE account_id = ? AND setup_session_id = ? AND expires_at > ?""",
                step, accountId, sessionId, now.asJdbcTimestamp(),
            ),
        )
        jdbc.update(
            """UPDATE refresh_families SET status = 'REVOKED', revoke_reason = 'LOGOUT',
                revoked_at = GREATEST(last_activity_at, ?), reuse_detected_at = NULL
                WHERE account_id = ? AND id <> ? AND status = 'ACTIVE'""",
            now.asJdbcTimestamp(), accountId, sessionId,
        )
    }

    override fun consumeStep(accountId: UUID, step: Long) {
        requireActiveTransaction("Consume authenticator step")
        requireSingleRow(
            "Consume authenticator step",
            jdbc.update(
                """UPDATE account_second_factors SET last_accepted_step = ?
                    WHERE account_id = ? AND last_accepted_step < ?""",
                step, accountId, step,
            ),
        )
        markVerified(accountId)
    }

    override fun consumeRecoveryCode(accountId: UUID, verifier: ByteArray): Boolean {
        requireActiveTransaction("Consume recovery code")
        val consumed = jdbc.update(
            "DELETE FROM account_recovery_codes WHERE account_id = ? AND verifier = ?", accountId, verifier,
        ) == 1
        if (consumed) markVerified(accountId)
        return consumed
    }

    private fun markVerified(accountId: UUID) {
        jdbc.queryForObject(
            "SELECT set_config('cookie.factor_verified', ?, true)", String::class.java, accountId.toString(),
        )
    }

    override fun replaceRecoveryCodes(accountId: UUID, verifiers: List<ByteArray>) {
        requireActiveTransaction("Replace recovery codes")
        jdbc.update("DELETE FROM account_recovery_codes WHERE account_id = ?", accountId)
        for (verifier in verifiers) {
            requireSingleRow(
                "Add recovery code",
                jdbc.update(
                    "INSERT INTO account_recovery_codes(account_id, verifier) VALUES (?, ?)", accountId, verifier,
                ),
            )
        }
    }

    override fun remove(accountId: UUID) {
        requireActiveTransaction("Disable second factor")
        requireSingleRow(
            "Disable second factor",
            jdbc.update("DELETE FROM account_second_factors WHERE account_id = ?", accountId),
        )
    }

    @Scheduled(fixedDelayString = "PT10M", initialDelayString = "PT10M")
    fun discardExpiredSetups() {
        jdbc.update(
            """DELETE FROM account_second_factors WHERE account_id IN (
                SELECT account_id FROM account_second_factors WHERE expires_at <= statement_timestamp()
                ORDER BY expires_at LIMIT 500 FOR UPDATE SKIP LOCKED
            )""",
        )
    }
}
