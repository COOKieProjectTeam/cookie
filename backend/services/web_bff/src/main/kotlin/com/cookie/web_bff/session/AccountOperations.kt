package com.cookie.web_bff.session

import com.cookie.web_bff.generated.browser.model.*
import tools.jackson.databind.JsonNode
import java.sql.Timestamp
import java.time.ZoneOffset
import java.util.UUID

/** Browser-visible state is scoped to an authenticated session, never to an email address. */
internal class AccountOperations(
    private val store: SessionStore,
    val site: SiteIdentity,
) {
    private val db = store.db
    val deletions = DeletionOperations(store, site)

    fun account(session: AuthorizedSession): BrowserCurrentAccount {
        val result = site.read<BrowserCurrentAccount>(site.call("account", session = session))
        if (result.id != session.account) throw SessionUnavailable()
        return result
    }

    fun locale(session: AuthorizedSession, patch: BrowserLocale? = null): BrowserLocale {
        if (patch != null && (patch.version < 1 || patch.locale !in setOf("ru", "en"))) throw invalid()
        // User authenticates JWTs offline. The caller checked the live Identity family first.
        if (patch != null) return saveLocale(session, patch)
        // Only reconcile commands observed before the GET. A late read must never
        // retire a newer command or the key for a retry at the observed version.
        val pending = db.query(
            "SELECT command_key FROM web_bff.locale_commands WHERE session_hash=?",
            { rs, _ -> rs.getObject(1, UUID::class.java) }, session.hash,
        )
        val current = readLocale(session, site.call("profile", session = session))
        for (key in pending) db.update(
            "DELETE FROM web_bff.locale_commands WHERE session_hash=? AND command_key=? AND profile_version>?",
            session.hash, key, current.version,
        )
        return current
    }

    private fun readLocale(session: AuthorizedSession, profile: JsonNode): BrowserLocale = try {
        require(profile.required("userId").asString() == session.account.toString())
        val version = profile.required("version")
        require(version.isIntegralNumber && version.canConvertToLong())
        BrowserLocale(version.asLong(), profile.required("locale").asString())
            .also { require(it.locale in setOf("ru", "en") && it.version > 0) }
    } catch (_: Exception) { throw SessionUnavailable() }

    // A definite reply ends this command. A lost reply or 503 must reuse the original UUIDv4
    // even on another replica. A later explicit save with a stale version gets a fresh key.
    private fun saveLocale(session: AuthorizedSession, patch: BrowserLocale): BrowserLocale {
        val key = db.query(
            """INSERT INTO web_bff.locale_commands AS prior(session_hash, locale, profile_version, command_key)
               SELECT session_hash, ?, ?, ? FROM web_bff.sessions
               WHERE session_hash=? AND revoked_at IS NULL AND expires_at>clock_timestamp() FOR UPDATE
               ON CONFLICT(session_hash, locale) DO UPDATE
               SET profile_version=excluded.profile_version,
                   command_key=CASE WHEN prior.profile_version=excluded.profile_version
                                    THEN prior.command_key ELSE excluded.command_key END
               WHERE prior.profile_version<=excluded.profile_version RETURNING command_key""",
            { rs, _ -> rs.getObject(1, UUID::class.java) }, patch.locale, patch.version, UUID.randomUUID(), session.hash,
        ).singleOrNull() ?: throw LoginConflict()
        fun finish() {
            db.update("DELETE FROM web_bff.locale_commands WHERE session_hash=? AND locale=? AND command_key=?",
                session.hash, patch.locale, key)
        }
        val result = try { site.call("profile", patch, session, key = key) } catch (failure: ApiFailure) {
            if (failure.status != 429) finish()
            throw failure
        }
        val updated = readLocale(session, result)
        if (updated.version != patch.version + 1 || updated.locale != patch.locale) throw SessionUnavailable()
        finish()
        return updated
    }

    fun startChange(session: AuthorizedSession, input: BrowserEmailChangeStart): BrowserEmailChallengeReceipt {
        val receipt = site.read<BrowserEmailChallengeReceipt>(site.call("email/change/start", input, session, 202))
        val saved = db.update(
            """INSERT INTO web_bff.email_changes(session_hash,challenge_id,expires_at)
               SELECT session_hash, ?, ? FROM web_bff.sessions WHERE session_hash = ? AND revoked_at IS NULL
               AND expires_at > clock_timestamp() AND email_generation = ? FOR UPDATE""",
            receipt.challengeId, Timestamp.from(receipt.expiresAt.toInstant()), session.hash, session.generation,
        )
        if (saved != 1) throw LoginConflict()
        return receipt
    }

    fun pending(session: AuthorizedSession) = BrowserEmailChanges(db.query(
        """SELECT challenge_id, expires_at FROM web_bff.email_changes
           WHERE session_hash=? AND expires_at > clock_timestamp() ORDER BY expires_at DESC, challenge_id DESC""",
        { rs, _ -> BrowserEmailChallengeReceipt(rs.getObject(1, UUID::class.java),
            rs.getTimestamp(2).toInstant().atOffset(ZoneOffset.UTC)) }, session.hash,
    ))

    fun confirmFactor(session: AuthorizedSession, input: BrowserTwoFactorProof): BrowserTwoFactorRecoveryCodes {
        val codes = site.read<BrowserTwoFactorRecoveryCodes>(site.call("two-factor/confirm", input, session))
        store.tx.executeWithoutResult {
            db.update("UPDATE web_bff.sessions SET email_generation=email_generation+1 WHERE session_hash=?", session.hash)
            db.update("DELETE FROM web_bff.email_changes WHERE session_hash=?", session.hash)
            db.update("DELETE FROM web_bff.sessions WHERE account_id=? AND sid<>? AND created_at<=?",
                session.account, session.sid, Timestamp.from(session.startedAt))
        }
        return codes
    }

    fun revoke(session: AuthorizedSession, input: BrowserSessionRevocation) {
        if ((input.sessionId != null) == (input.all == true)) throw invalid()
        site.call("sessions/revoke", input, session, 204)
        if (input.sessionId != null) {
            db.update("DELETE FROM web_bff.sessions WHERE account_id=? AND sid=?", session.account, input.sessionId)
        } else closeAll(session)
    }

    // Only invalidate rows that predate the operation. Later logins may be legitimate.
    // Identity remains authoritative for concurrent in-flight logins and remote devices.
    fun closeAll(session: AuthorizedSession) {
        db.update("DELETE FROM web_bff.sessions WHERE account_id=? AND created_at<=?",
            session.account, Timestamp.from(session.startedAt))
    }
}

internal fun invalid() = ApiFailure(400, "INVALID_REQUEST")
