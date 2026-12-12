package com.cookie.media

import com.cookie.media.generated.model.MediaErrorDetails
import org.springframework.jdbc.core.JdbcTemplate
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID

/** Called under both reservation locks. All windows use the statement time after acquiring them. */
internal fun checkQuota(jdbc: JdbcTemplate, limits: MediaLimits, account: UUID, size: Long) {
    val reservation = size + MediaLimits.MAX_OUTPUT
    val space = jdbc.queryForObject("""
        SELECT count(*) FILTER (WHERE owner_id=? AND status IN ('PENDING','PROCESSING')) AS active,
               coalesce(sum(bytes) FILTER (WHERE owner_id=?),0) > ? AS owner_full,
               coalesce(sum(bytes),0) > ? AS project_full
        FROM (
            SELECT owner_id,status,output_reservation + CASE WHEN input_removed THEN 0 ELSE input_size END AS bytes
            FROM media_objects
        ) usage
    """, { rs, _ -> Space(rs.getLong("active"), rs.getBoolean("owner_full"), rs.getBoolean("project_full")) },
        account, account, limits.storedBytes - reservation, limits.projectBytes - reservation)

    // No reliable retry time when space or a processing slot must be freed first.
    if (space.ownerFull) reject("STORAGE_LIMIT", limits.storedBytes)
    if (space.active >= limits.activeUploads) reject("ACTIVE_UPLOADS", limits.activeUploads.toLong())
    if (size > limits.dailyBytes) reject("DAILY_UPLOAD_BYTES", limits.dailyBytes)
    if (space.projectFull) throw MediaFailure(429, "MEDIA_CAPACITY_EXCEEDED")

    // Read newest first. The first receipt that no longer fits must expire along with all older ones.
    // The byte window can therefore require several expirations even when a single count slot would suffice.
    val windows = jdbc.queryForObject("""
        WITH recent AS (
            SELECT created_at, row_number() OVER newest AS position,
                   sum(input_size) OVER newest AS total_bytes
            FROM media_objects
            WHERE owner_id=? AND created_at > statement_timestamp() - interval '24 hours'
            WINDOW newest AS (ORDER BY created_at DESC, id ROWS UNBOUNDED PRECEDING)
        )
        SELECT statement_timestamp() AS checked_at,
               max(created_at) FILTER (WHERE position=?) + interval '1 minute' AS account_rate,
               max(created_at) FILTER (WHERE position=?) + interval '24 hours' AS daily_count,
               max(created_at) FILTER (WHERE total_bytes>?) + interval '24 hours' AS daily_bytes,
               (SELECT created_at + interval '1 minute' FROM media_objects
                WHERE created_at > statement_timestamp() - interval '1 minute'
                ORDER BY created_at DESC OFFSET ? LIMIT 1) AS project_rate
        FROM recent
    """, { rs, _ ->
        val now = rs.getObject("checked_at", OffsetDateTime::class.java)
        fun remaining(column: String): Duration {
            val until = rs.getObject(column, OffsetDateTime::class.java) ?: return Duration.ZERO
            return Duration.between(now, until).coerceAtLeast(Duration.ZERO)
        }
        Windows(remaining("account_rate"), remaining("daily_count"), remaining("daily_bytes"),
            remaining("project_rate"))
    }, account, limits.perMinute, limits.dailyUploads, limits.dailyBytes - size, limits.projectPerMinute - 1)

    val ownerWait = maxOf(windows.rate, windows.count, windows.bytes)
    val wait = maxOf(ownerWait, windows.projectRate)
    if (wait.isZero) return
    // Compare exact deadlines first. Only the HTTP header needs whole seconds.
    val seconds = wait.seconds + if (wait.nano == 0) 0L else 1L
    when {
        ownerWait.isZero -> throw MediaFailure(429, "MEDIA_CAPACITY_EXCEEDED", retryAfterSeconds = seconds)
        ownerWait == windows.count -> reject("DAILY_UPLOAD_COUNT", limits.dailyUploads.toLong(), seconds)
        ownerWait == windows.bytes -> reject("DAILY_UPLOAD_BYTES", limits.dailyBytes, seconds)
        else -> reject("UPLOAD_RATE", limits.perMinute.toLong(), seconds)
    }
}

private data class Space(val active: Long, val ownerFull: Boolean, val projectFull: Boolean)
private data class Windows(val rate: Duration, val count: Duration, val bytes: Duration, val projectRate: Duration)

private fun reject(reason: String, limit: Long, retry: Long? = null): Nothing =
    throw MediaFailure(429, "MEDIA_QUOTA_EXCEEDED", MediaErrorDetails(reason, limit), retry)
