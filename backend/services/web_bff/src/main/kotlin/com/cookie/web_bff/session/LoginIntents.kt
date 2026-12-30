package com.cookie.web_bff.session

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Instant

class LoginConflict : RuntimeException()

/**
 * A browser receives an anonymous nonce, never an authenticated session ID chosen
 * before login. The row serializes consumption across replicas. Its only authority
 * after issuance is to cancel that exact login when the reply is still in flight.
 */
internal class LoginIntents(
    private val db: JdbcTemplate,
    private val tx: TransactionTemplate,
    private val secrets: SessionSecrets,
) {
    class Attempt(val hash: String, val startedAt: Instant)
    class Result(val cookie: String?, val revocation: SessionStore.Claim?)

    fun prepare(existing: String?): String {
        if (existing != null && db.queryForObject(
                """SELECT EXISTS(SELECT 1 FROM web_bff.login_intents
                   WHERE nonce_hash = ? AND claimed_at IS NULL AND expires_at > clock_timestamp())""",
                Boolean::class.java, secrets.hash(existing),
            ) == true
        ) return existing
        // A read with the old anonymous cookie after a lost reply must fence
        // the in-flight provider call, or revoke its as-yet unconfirmed result.
        if (existing != null) tx.executeWithoutResult {
            // DELETE may wait for a publisher. Under READ COMMITTED a second
            // statement sees the session inserted by that just-committed login.
            val id = cancel(existing) ?: return@executeWithoutResult
            db.update(
                """UPDATE web_bff.sessions SET revoked_at = clock_timestamp(), access_cipher = NULL
                   WHERE session_hash = ? AND revoked_at IS NULL""", id,
            )
        }
        val nonce = randomId()
        db.update(
            """INSERT INTO web_bff.login_intents(nonce_hash, expires_at)
               VALUES (?, clock_timestamp() + interval '15 minutes')""",
            secrets.hash(nonce),
        )
        return nonce
    }

    // The claim is committed before the provider call. Neither a duplicate nor
    // an ambiguous retry can submit the same intent twice.
    fun claim(nonce: String): Attempt = checkNotNull(tx.execute {
        val hash = secrets.hash(nonce) ?: throw LoginConflict()
        val at = db.query(
            """UPDATE web_bff.login_intents SET claimed_at = clock_timestamp()
               WHERE nonce_hash = ? AND claimed_at IS NULL AND expires_at > clock_timestamp()
               RETURNING claimed_at""",
            { rs, _ -> rs.getTimestamp(1).toInstant() }, hash,
        ).singleOrNull() ?: throw LoginConflict()
        // A start operation can hold this intent while publishing its reservation.
        // Read it in a second statement after taking the lock (READ COMMITTED).
        if (db.queryForObject(
            """SELECT EXISTS(SELECT 1 FROM web_bff.activations WHERE nonce_hash=?
               AND expires_at>clock_timestamp() AND unresolved_confirmations=0)""", Boolean::class.java, hash,
        ) == true) throw LoginConflict()
        Attempt(hash, at)
    })

    // Only a definitive rejection can release this intent for corrected credentials.
    fun release(attempt: Attempt) {
        db.update(
            """UPDATE web_bff.login_intents SET claimed_at = NULL
               WHERE nonce_hash = ? AND claimed_at = ? AND session_hash IS NULL""",
            attempt.hash, Timestamp.from(attempt.startedAt),
        )
    }

    fun finish(attempt: Attempt, pair: Credentials, store: SessionStore): Result = checkNotNull(tx.execute {
        val cookie = store.create(pair, attempt.startedAt)
        val sessionId = checkNotNull(secrets.hash(cookie))
        val accepted = db.update(
            """UPDATE web_bff.login_intents SET session_hash = ?, expires_at = clock_timestamp() + interval '1 minute'
               WHERE nonce_hash = ? AND claimed_at = ? AND session_hash IS NULL
                 AND expires_at > clock_timestamp()
                 AND EXISTS (SELECT 1 FROM web_bff.sessions
                             WHERE session_hash = ? AND access_until > clock_timestamp())""",
            sessionId, attempt.hash, Timestamp.from(attempt.startedAt), sessionId,
        )
        // Cancellation or expiry won the race. Keep even a very late response's
        // still-live refresh credential for revocation, never for browser access.
        if (accepted == 1) Result(cookie, null) else Result(null, store.revokeInTransaction(sessionId, pair.account != null))
    })

    // In the same transaction as local logout, invalidate any pending completion.
    fun cancel(nonce: String): String? = db.query(
        "DELETE FROM web_bff.login_intents WHERE nonce_hash = ? RETURNING session_hash",
        { rs, _ -> rs.getString(1) }, secrets.hash(nonce),
    ).singleOrNull()

    fun acknowledge(id: String) {
        // Acknowledgement and an anonymous cancellation compete for the same
        // row. Only the winner can delete it. Expired acknowledgements fail closed.
        db.update(
            """WITH received AS (
                   DELETE FROM web_bff.login_intents WHERE session_hash = ?
                   RETURNING session_hash, expires_at
               )
               UPDATE web_bff.sessions SET revoked_at = clock_timestamp(), access_cipher = NULL
               FROM received WHERE sessions.session_hash = received.session_hash
                 AND sessions.revoked_at IS NULL AND received.expires_at <= clock_timestamp()""", id,
        )
    }

    // Skip concurrent publishers. A lost reply leaves a revocation job, not an active login.
    fun purgeExpired() {
        db.update(
            """WITH abandoned AS (
                   DELETE FROM web_bff.login_intents WHERE nonce_hash IN (
                       SELECT nonce_hash FROM web_bff.login_intents WHERE expires_at <= now()
                       ORDER BY expires_at LIMIT 500 FOR UPDATE SKIP LOCKED
                   ) RETURNING session_hash
               )
               UPDATE web_bff.sessions SET revoked_at = clock_timestamp(), access_cipher = NULL
               FROM abandoned WHERE sessions.session_hash = abandoned.session_hash AND sessions.revoked_at IS NULL""",
        )
    }
}
