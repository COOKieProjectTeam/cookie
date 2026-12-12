package com.cookie.media

import com.cookie.media.generated.internalapi.model.ResolveMediaResponse
import com.cookie.media.generated.internalapi.model.ResolvedMedia
import com.cookie.media.generated.model.MediaErrorDetails
import com.cookie.media.generated.model.MediaObject
import com.cookie.media.generated.model.MediaUpload
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.sql.ResultSet
import java.time.Clock
import java.time.Duration
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

internal class MediaFailure(
    val status: Int, val code: String,
    val details: MediaErrorDetails? = null, val retryAfterSeconds: Long? = null,
) : RuntimeException(code)
private fun missing(): Nothing = throw MediaFailure(404, "MEDIA_NOT_FOUND")
private fun conflict(): Nothing = throw MediaFailure(409, "UPLOAD_CONFLICT")
private fun invalid(): Nothing = throw MediaFailure(400, "INVALID_INPUT")

@ConfigurationProperties("cookie.media.limits")
internal data class MediaLimits(
    val maxFileBytes: Long = MAX_FILE_BYTES,
    val activeUploads: Int = 3,
    val perMinute: Int = 5,
    val dailyUploads: Int = 30,
    val dailyBytes: Long = 100L shl 20,
    val storedBytes: Long = 1L shl 30,
    val projectBytes: Long = 50L shl 30,
    val projectPerMinute: Int = 300,
    val signedSeconds: Long = 300,
    val orphanHours: Long = 24,
) {
    init {
        require(maxFileBytes in 1..MAX_FILE_BYTES && activeUploads > 0 && perMinute > 0 && dailyUploads > 0)
        require(dailyBytes > 0 && storedBytes > 0 && projectBytes > 0 && projectPerMinute > 0)
        require(signedSeconds in 10..900 && orphanHours in 1..168)
    }
    companion object {
        const val MAX_FILE_BYTES = 10L shl 20
        const val MAX_OUTPUT = 2L shl 20
    }
}

internal fun incoming(id: UUID) = "incoming/$id"
internal fun variant(id: UUID, generation: UUID, name: String) = "ready/$id/$generation/$name"

internal data class Photo(
    val id: UUID, val purpose: String, val type: String, val size: Long, val status: String,
    val putUntil: OffsetDateTime, val generation: UUID?,
) {
    constructor(rs: ResultSet) : this(
        rs.getObject("id", UUID::class.java), rs.getString("purpose"), rs.getString("content_type"),
        rs.getLong("size_bytes"), rs.getString("status"), rs.getObject("put_until", OffsetDateTime::class.java),
        rs.getObject("ready_id", UUID::class.java),
    )
}

@Service
internal class MediaService(
    private val jdbc: JdbcTemplate,
    private val tx: TransactionTemplate,
    private val storage: ObjectStorage,
    private val limits: MediaLimits,
    private val clock: Clock,
) {
    // All user-facing state transitions and deletion are serialized for one owner.
    // The global lock is acquired last and only by operations increasing storage.
    internal fun lock(account: UUID) {
        jdbc.query("SELECT pg_advisory_xact_lock(1875,hashtext(?))", { _, _ -> Unit }, account.toString())
    }

    private fun <T : Any> owned(account: UUID, block: () -> T): T = tx.execute {
        lock(account)
        if (jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM account_tombstones WHERE account_id=?)",
                Boolean::class.java, account) == true) throw MediaFailure(403, "ACCOUNT_DELETED")
        block()
    }

    fun create(account: UUID, key: UUID, purpose: String, type: String, size: Long): MediaUpload {
        checkPurpose(purpose)
        if (type !in setOf("image/jpeg", "image/png", "image/webp") || size < 1) invalid()
        if (size > MediaLimits.MAX_FILE_BYTES) throw MediaFailure(413, "FILE_TOO_LARGE")
        return owned(account) {
            val existing = jdbc.query("$SELECT WHERE m.owner_id=? AND m.request_key=?",
                { rs, _ -> Photo(rs) }, account, key).singleOrNull()
            if (existing != null) {
                if (existing.status != "PENDING" || existing.type != type || existing.size != size ||
                    existing.purpose != purpose) conflict()
                return@owned permission(existing)
            }
            // A configuration change cannot revoke a previously issued PUT.
            if (size > limits.maxFileBytes) throw MediaFailure(413, "FILE_TOO_LARGE")
            jdbc.query("SELECT pg_advisory_xact_lock(1876,0)", { _, _ -> Unit })
            checkQuota(jdbc, limits, account, size)
            val id = UUID.randomUUID()
            jdbc.update("""
                INSERT INTO media_objects(id,owner_id,request_key,purpose,input_type,input_size,status,
                    put_until,expire_at,output_reservation)
                VALUES (?,?,?,?,?,?,'PENDING',clock_timestamp()+?*interval '1 second',
                        clock_timestamp()+?*interval '1 second'+interval '15 minutes',?)
            """, id, account, key, purpose, type, size, limits.signedSeconds, limits.signedSeconds, MediaLimits.MAX_OUTPUT)
            permission(find(account, id))
        }
    }

    // Signing is purely local. Keep it under the owner lock so deletion serializes with issuance.
    private fun permission(photo: Photo): MediaUpload {
        // Never restart the expiry window on an idempotent retry.
        val deadline = photo.putUntil.toInstant()
        // A pause between computing the duration and signing must never extend the original PUT.
        repeat(2) {
            val seconds = (deadline.epochSecond - clock.instant().epochSecond).coerceAtMost(limits.signedSeconds)
            if (seconds < 1) conflict()
            val signed = storage.signPut(incoming(photo.id), photo.type, photo.size, Duration.ofSeconds(seconds))
            if (signed.expiresAt <= deadline) {
                return MediaUpload(photo.id, signed.url, "PUT", signed.headers, signed.expiresAt.atOffset(ZoneOffset.UTC))
            }
        }
        throw MediaFailure(503, "TEMPORARILY_UNAVAILABLE")
    }

    fun complete(account: UUID, id: UUID): MediaObject {
        val before = owned(account) {
            val photo = find(account, id)
            // Charge each HEAD before I/O, even if the request times out or the object is absent.
            if (photo.status == "PENDING" && jdbc.update("""
                UPDATE media_objects SET verification_attempts=verification_attempts+1
                WHERE owner_id=? AND id=? AND status='PENDING' AND verification_attempts<6
            """, account, id) != 1) throw MediaFailure(429, "VERIFICATION_LIMIT_EXCEEDED")
            photo
        }
        if (before.status != "PENDING") return get(account, id)
        if (!storage.verify(incoming(id), before.type, before.size)) throw MediaFailure(409, "UPLOAD_NOT_VERIFIED")
        return owned(account) {
            jdbc.update("""
                UPDATE media_objects SET status='PROCESSING', available_at=clock_timestamp(),
                    expire_at=clock_timestamp()+?*interval '1 hour'
                WHERE owner_id=? AND id=? AND status='PENDING' AND expire_at>clock_timestamp()
            """, limits.orphanHours, account, id)
            describe(find(account, id))
        }
    }

    fun get(account: UUID, id: UUID): MediaObject = owned(account) { describe(find(account, id)) }

    fun delete(account: UUID, id: UUID) {
        owned(account) {
            val found = jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM media_objects WHERE owner_id=? AND id=?)",
                Boolean::class.java, account, id)
            if (found != true) missing()
            erase(jdbc, "owner_id=? AND id=?", account, id)
        }
    }

    fun resolve(account: UUID, ids: List<UUID>, purpose: String, attach: Boolean): ResolveMediaResponse {
        checkPurpose(purpose)
        if (ids.size !in 1..100 || ids.distinct().size != ids.size) invalid()
        return owned(account) {
            val slots = ids.joinToString(",") { "?" }
            val rows = jdbc.query("""
                $SELECT WHERE m.owner_id=? AND m.purpose=? AND m.status='READY' AND m.id IN ($slots)
                  AND (m.expire_at IS NULL OR m.expire_at>clock_timestamp()) ORDER BY m.id FOR UPDATE OF m
            """, { rs, _ -> Photo(rs) }, account, purpose, *ids.toTypedArray())
            if (attach) {
                if (rows.size != ids.size) missing()
                // Only Nutrition's committed outbox fact makes the retention permanent.
                jdbc.update("""
                    UPDATE media_objects SET expire_at=greatest(expire_at,clock_timestamp()+interval '24 hours')
                    WHERE owner_id=? AND id IN ($slots) AND expire_at IS NOT NULL
                """, account, *ids.toTypedArray())
            }
            ResolveMediaResponse(rows.map {
                val photo = describe(it)
                ResolvedMedia(it.id, requireNotNull(photo.url), requireNotNull(photo.thumbnailUrl))
            })
        }
    }

    private fun find(account: UUID, id: UUID): Photo {
        // The expiry sweep skips locked rows and does not take the account lock. Read the
        // variant in a fresh snapshot in case we waited for a concurrent publication.
        if (jdbc.query("SELECT id FROM media_objects WHERE owner_id=? AND id=? AND status<>'DELETED' FOR UPDATE",
                { _, _ -> true }, account, id).isEmpty()) missing()
        return jdbc.query("""
            $SELECT WHERE m.owner_id=? AND m.id=? AND (expire_at IS NULL OR expire_at>clock_timestamp())
        """, { rs, _ -> Photo(rs) }, account, id).singleOrNull() ?: missing()
    }

    private fun describe(photo: Photo): MediaObject {
        val generation = photo.generation
        val ttl = Duration.ofSeconds(limits.signedSeconds)
        val full = generation?.let { storage.signGet(variant(photo.id, it, "full"), ttl) }
        val thumbnail = generation?.let { storage.signGet(variant(photo.id, it, "thumbnail"), ttl) }
        val expiry = if (full != null && thumbnail != null) minOf(full.expiresAt, thumbnail.expiresAt) else null
        return MediaObject(photo.id, photo.purpose, photo.type, photo.size, photo.status,
            full?.url, thumbnail?.url, expiry?.atOffset(ZoneOffset.UTC))
    }

    private fun checkPurpose(purpose: String) {
        if (purpose != "DISH_PHOTO" && purpose != "SAVED_DISH_PHOTO") invalid()
    }

    companion object {
        private const val SELECT = """
            SELECT m.*,coalesce(v.content_type,m.input_type) AS content_type,coalesce(v.full_size,m.input_size) AS size_bytes
            FROM media_objects m LEFT JOIN media_variants v ON (m.id,m.ready_id)=(v.media_id,v.generation)
        """
    }
}

// Call only with fixed SQL predicates, in a transaction. Deleted receipts still count towards daily limits.
internal fun erase(jdbc: JdbcTemplate, predicate: String, vararg args: Any) {
    val removed = jdbc.query("""
        UPDATE media_objects SET status='DELETED',expire_at=NULL,available_at=NULL,lease_id=NULL,ready_id=NULL,
            input_cleanup_at=CASE WHEN NOT input_removed THEN greatest(put_until+interval '1 minute',now()) END
        WHERE status<>'DELETED' AND ($predicate) RETURNING id
    """, { rs, _ -> rs.getObject(1, UUID::class.java) }, *args)
    // A concurrent publication may have committed while UPDATE waited. Use a fresh
    // READ COMMITTED statement snapshot to also see its newly published pair.
    for (batch in removed.chunked(500)) {
        val slots = batch.joinToString(",") { "?" }
        jdbc.update("UPDATE media_variants SET cleanup_at=clock_timestamp() WHERE media_id IN ($slots) AND cleanup_at IS NULL",
            *batch.toTypedArray())
    }
}
