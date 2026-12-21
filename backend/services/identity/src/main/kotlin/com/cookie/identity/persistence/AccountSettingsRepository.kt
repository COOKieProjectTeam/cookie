package com.cookie.identity.persistence

import com.cookie.identity.application.InvalidAccessTokenException
import com.cookie.identity.application.InvalidCredentialsException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import java.time.OffsetDateTime
import java.util.UUID

@Repository
class AccountSettingsRepository(private val jdbc: JdbcTemplate) {
    fun credentialVersion(owner: UUID): Long =
        jdbc.query("SELECT credential_version FROM email_credentials WHERE account_id = ?",
            { row, _ -> row.getLong(1) }, owner,
        ).singleOrNull() ?: throw InvalidAccessTokenException()

    fun replacePassword(owner: UUID, version: Long, hash: String) {
        requireActiveTransaction("Change password")
        if (jdbc.queryForObject("SELECT identity_replace_credential(?, ?, ?, NULL)", Boolean::class.java,
                owner, version, hash) != true
        ) throw InvalidCredentialsException()
    }

    fun activeSessions(owner: UUID, current: UUID): List<SessionDetails> = jdbc.query(
        """SELECT id, created_at, last_activity_at, expires_at, device_id
            FROM refresh_families
            WHERE account_id = ? AND status = 'ACTIVE' AND expires_at > statement_timestamp()
            ORDER BY (id = ?) DESC, last_activity_at DESC, id""",
        { row, _ ->
            val id = row.getObject("id", UUID::class.java)
            SessionDetails(id, row.getObject("created_at", OffsetDateTime::class.java),
                row.getObject("last_activity_at", OffsetDateTime::class.java),
                row.getObject("expires_at", OffsetDateTime::class.java), id == current, row.getString("device_id"))
        }, owner, current,
    )

    fun revokeOne(owner: UUID, target: UUID) {
        requireActiveTransaction("Revoke one owned session")
        // Absent, foreign and already revoked targets have identical observable results.
        jdbc.update(
            """UPDATE refresh_families SET status = 'REVOKED', revoke_reason = 'LOGOUT',
                revoked_at = GREATEST(last_activity_at, clock_timestamp())
                WHERE id = ? AND account_id = ? AND status = 'ACTIVE'""", target, owner,
        )
    }

    fun receipt(hash: String): DeletionEvidence? = jdbc.query(
        """SELECT id, requested_at, NULL::timestamptz completed_at FROM account_deletion_requests
                WHERE status_secret_hash = ?
            UNION ALL
            SELECT id, requested_at, completed_at FROM account_deletion_receipts
                WHERE status_secret_hash = ? AND completed_at > statement_timestamp() - interval '30 days'""",
        { row, _ -> DeletionEvidence(row.getObject("id", UUID::class.java),
            row.getObject("requested_at", OffsetDateTime::class.java), row.getObject("completed_at", OffsetDateTime::class.java))
        }, hash, hash,
    ).singleOrNull()
}

class SessionDetails(
    val id: UUID,
    val createdAt: OffsetDateTime,
    val lastActivityAt: OffsetDateTime,
    val expiresAt: OffsetDateTime,
    val current: Boolean,
    val deviceId: String?,
)

class DeletionEvidence(val id: UUID, val requestedAt: OffsetDateTime, val completedAt: OffsetDateTime?)
