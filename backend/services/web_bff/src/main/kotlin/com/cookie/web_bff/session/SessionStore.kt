package com.cookie.web_bff.session

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Short transactions only. A worker sends credentials only after its claim has committed. */
class SessionStore(
    internal val db: JdbcTemplate,
    transactions: PlatformTransactionManager,
    internal val secrets: SessionSecrets,
) {
    internal val tx = TransactionTemplate(transactions).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }

    internal fun snapshot(cookie: String): AuthorizedSession? {
        val hash = secrets.hash(cookie) ?: return null
        return db.query(
            """SELECT access_cipher, account_id, sid, email_generation, clock_timestamp() FROM web_bff.sessions
               WHERE session_hash=? AND revoked_at IS NULL AND pending_cipher IS NULL
               AND account_id IS NOT NULL AND access_until > clock_timestamp() AND expires_at > clock_timestamp()""",
            { rs, _ ->
                AuthorizedSession(hash, secrets.open(hash, "access", rs.getBytes(1)),
                    rs.getObject(2, UUID::class.java), rs.getObject(3, UUID::class.java), rs.getLong(4), rs.getTimestamp(5).toInstant())
            }, hash,
        ).singleOrNull()
    }

    // Discard only the rejected snapshot. A newer access token may already have won.
    internal fun invalidate(session: AuthorizedSession) = tx.execute {
        val row = active(session.hash) ?: return@execute false
        if (!row.validAccess || row.pending != null || secrets.open(session.hash, "access", checkNotNull(row.access)) != session.token) {
            return@execute false
        }
        db.update("DELETE FROM web_bff.sessions WHERE session_hash=?", session.hash) == 1
    } == true

    internal val intents = LoginIntents(db, tx, secrets)

    private class Row(
        val id: String,
        val access: ByteArray?,
        val refresh: ByteArray,
        val pending: ByteArray?,
        val validAccess: Boolean,
        val bound: Boolean,
        val retryAt: Instant?,
        val leased: Boolean,
        val now: Instant,
    )

    private val mapper = RowMapper { rs, _ ->
        val now = rs.getTimestamp("observed_at").toInstant()
        Row(
            rs.getString("session_hash"), rs.getBytes("access_cipher"), rs.getBytes("refresh_cipher"),
            rs.getBytes("pending_cipher"), rs.getTimestamp("access_until").toInstant() > now,
            rs.getObject("account_id") != null,
            rs.getTimestamp("retry_at")?.toInstant(), rs.getTimestamp("lease_until")?.toInstant()?.isAfter(now) == true,
            now,
        )
    }

    internal sealed interface Access {
        object Missing : Access
        object Valid : Access
        object Busy : Access
    }

    internal class Claim(
        val id: String,
        val fence: UUID,
        val encryptedRefresh: ByteArray,
        val pending: ByteArray?,
        val startedAt: Instant,
    ) : Access

    internal fun create(pair: Credentials, startedAt: Instant): String {
        val cookie = randomId()
        val id = checkNotNull(secrets.hash(cookie))
        val accessUntil = Timestamp.from(startedAt.plusSeconds(pair.accessSeconds))
        val refreshUntil = Timestamp.from(startedAt.plusSeconds(pair.refreshSeconds))
        val created = db.update(
            """INSERT INTO web_bff.sessions
               (session_hash, access_cipher, refresh_cipher, access_until, expires_at, account_id, sid)
               SELECT ?, ?, ?, ?, ?, ?, ? WHERE ?::timestamptz > clock_timestamp()""",
            id, secrets.seal(id, "access", pair.access), secrets.seal(id, "refresh", pair.refresh),
            accessUntil, refreshUntil, pair.account, pair.sid, refreshUntil,
        )
        if (created != 1) throw LoginDenied()
        return cookie
    }

    // Sample time after acquiring the row. A waiting reader can outlive the session.
    private fun active(id: String): Row? = db.query(
        """WITH locked AS MATERIALIZED (
               SELECT * FROM web_bff.sessions WHERE session_hash = ? AND revoked_at IS NULL FOR UPDATE
           ), observed AS MATERIALIZED (
               SELECT *, clock_timestamp() AS observed_at FROM locked
           )
           SELECT * FROM observed WHERE expires_at > observed_at""", mapper, id,
    ).singleOrNull()

    internal fun access(cookie: String, live: Boolean? = null): Access {
        val id = secrets.hash(cookie) ?: return Access.Missing
        // Lock order is always intent before session, including cancellation and cleanup.
        // A confirmed login can no longer be cancelled by its old anonymous snapshot.
        intents.acknowledge(id)
        return checkNotNull(tx.execute {
            val row = active(id) ?: return@execute Access.Missing
            if (live != null && live != row.bound) return@execute Access.Missing
            if (row.pending == null && row.validAccess) {
                secrets.open(id, "access", checkNotNull(row.access))
                return@execute Access.Valid
            }
            if (row.leased) return@execute Access.Busy
            row.retryAt?.let { due ->
                if (due > row.now) throw SessionUnavailable(Duration.between(row.now, due).seconds + 1)
            }
            // A replica with the wrong key must leave the pending rotation and retry state untouched.
            secrets.open(id, "refresh", row.refresh)
            val key = row.pending ?: secrets.seal(id, "rotation", UUID.randomUUID().toString())
            claim(row, key)
        })
    }

    private fun claim(row: Row, pending: ByteArray?): Claim {
        val fence = UUID.randomUUID()
        db.update(
            """UPDATE web_bff.sessions SET claim_id = ?, lease_until = clock_timestamp() + interval '15 seconds',
               pending_cipher = ?, retry_at = NULL WHERE session_hash = ?""",
            fence, pending, row.id,
        )
        return Claim(row.id, fence, row.refresh, pending, row.now)
    }

    internal fun token(claim: Claim) = secrets.open(claim.id, "refresh", claim.encryptedRefresh)

    internal fun key(claim: Claim): UUID =
        UUID.fromString(secrets.open(claim.id, "rotation", checkNotNull(claim.pending)))

    // A logout, expiry or later lease invalidates the old fence, even if its response arrives last.
    internal fun complete(claim: Claim, pair: Credentials): Boolean = tx.execute {
        val row = active(claim.id) ?: return@execute false
        if (db.query(
                """SELECT NOT (account_id IS NOT DISTINCT FROM ? AND sid IS NOT DISTINCT FROM ?)
                   FROM web_bff.sessions WHERE session_hash=? AND claim_id=?""", { rs, _ -> rs.getBoolean(1) },
                pair.account, pair.sid, claim.id, claim.fence,
            ).singleOrNull() == true
        ) {
            discard(claim)
            return@execute false
        }
        val expiresAt = claim.startedAt.plusSeconds(pair.refreshSeconds)
        if (expiresAt <= row.now) {
            discard(claim)
            return@execute false
        }
        // Keep the new refresh credential if only the access token expired during the call.
        // Return false to re-read the winning state instead of reporting expired access as valid.
        db.query(
            """UPDATE web_bff.sessions
               SET access_cipher = ?, refresh_cipher = ?, pending_cipher = NULL, claim_id = NULL, lease_until = NULL,
                   access_until = least(expires_at, ?::timestamptz),
                   expires_at = least(expires_at, ?::timestamptz)
               WHERE session_hash = ? AND claim_id = ? AND revoked_at IS NULL AND expires_at > clock_timestamp()
               RETURNING access_until > clock_timestamp()""",
            { rs, _ -> rs.getBoolean(1) },
            secrets.seal(claim.id, "access", pair.access), secrets.seal(claim.id, "refresh", pair.refresh),
            Timestamp.from(claim.startedAt.plusSeconds(pair.accessSeconds)), Timestamp.from(expiresAt), claim.id, claim.fence,
        ).singleOrNull() == true
    } == true

    internal fun postpone(claim: Claim, seconds: Long) {
        db.update(
            """UPDATE web_bff.sessions SET claim_id = NULL, lease_until = NULL,
               retry_at = now() + ? * interval '1 second' WHERE session_hash = ? AND claim_id = ?""",
            seconds.coerceIn(1, Int.MAX_VALUE.toLong()), claim.id, claim.fence,
        )
    }

    // The row becomes an outbox item in the same commit that removes browser access.
    internal fun revoke(cookie: String?, nonce: String?, live: Boolean): Claim? = tx.execute {
        // A logout may precede delivery of the login response. In that case the
        // browser still sends the anonymous nonce and possibly an older, dead cookie.
        val issued = nonce?.let(intents::cancel)
        val id = issued ?: cookie?.let(secrets::hash) ?: return@execute null
        revokeInTransaction(id, live)
    }

    internal fun revokeInTransaction(id: String, live: Boolean): Claim? {
        val row = active(id) ?: return null
        db.update(
            """UPDATE web_bff.sessions SET revoked_at = clock_timestamp(), access_cipher = NULL,
               pending_cipher = NULL, claim_id = NULL, lease_until = NULL, retry_at = NULL
               WHERE session_hash = ?""",
            id,
        )
        // A misconfigured replica still closes local access. Only the matching
        // provider may handle this credential, synchronously or in maintenance.
        return if (row.bound == live) claim(row, null) else null
    }

    internal fun takeLogout(live: Boolean): Claim? = tx.execute {
        val row = db.query(
            """SELECT *, clock_timestamp() AS observed_at FROM web_bff.sessions
               WHERE revoked_at IS NOT NULL AND expires_at > now()
                 AND (account_id IS NOT NULL) = ?
                 AND COALESCE(retry_at, lease_until, revoked_at) <= now()
               ORDER BY COALESCE(retry_at, lease_until, revoked_at), session_hash
               LIMIT 1 FOR UPDATE SKIP LOCKED""", mapper, live,
        ).singleOrNull() ?: return@execute null
        claim(row, null)
    }

    internal fun discard(claim: Claim): Boolean =
        db.update("DELETE FROM web_bff.sessions WHERE session_hash = ? AND claim_id = ?", claim.id, claim.fence) == 1

    internal fun purgeExpired() {
        intents.purgeExpired()
        for (table in listOf("activations", "email_changes", "deletion_receipts")) {
            db.update("""DELETE FROM web_bff.$table WHERE ctid IN
               (SELECT ctid FROM web_bff.$table WHERE expires_at <= now() ORDER BY expires_at LIMIT 100 FOR UPDATE SKIP LOCKED)""")
        }
        db.update(
            """DELETE FROM web_bff.sessions WHERE session_hash IN
               (SELECT session_hash FROM web_bff.sessions WHERE expires_at <= now()
                ORDER BY expires_at LIMIT 100 FOR UPDATE SKIP LOCKED)""",
        )
    }
}
