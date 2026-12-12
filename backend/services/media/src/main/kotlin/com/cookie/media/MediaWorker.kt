package com.cookie.media

import io.micrometer.core.instrument.MeterRegistry
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

@Component
internal class MediaWorker(
    private val jdbc: JdbcTemplate,
    private val tx: TransactionTemplate,
    private val storage: ObjectStorage,
    private val processor: PhotoProcessor,
    private val metrics: MeterRegistry,
) {
    private data class Job(val id: UUID, val token: UUID, val size: Long, val type: String, val attempts: Int)
    private companion object { const val MAX_ATTEMPTS = 6 }

    private fun claim(): Job? = tx.execute {
        val token = UUID.randomUUID()
        val job = jdbc.query("""
            SELECT id,input_size,input_type,attempts FROM media_objects WHERE available_at<=statement_timestamp()
              AND status='PROCESSING' AND expire_at>statement_timestamp()
              AND (attempts>=? OR NOT EXISTS (SELECT 1 FROM media_variants v WHERE v.media_id=media_objects.id))
            ORDER BY available_at,id FOR UPDATE SKIP LOCKED LIMIT 1
        """, { rs, _ -> Job(rs.getObject(1, UUID::class.java), token, rs.getLong(2), rs.getString(3), rs.getInt(4) + 1) },
            MAX_ATTEMPTS).singleOrNull() ?: return@execute null
        // A crash consumes the attempt too. Fence the expired lease without starting more S3 work.
        if (job.attempts > MAX_ATTEMPTS) {
            jdbc.update("""
                UPDATE media_objects SET status='FAILED',available_at=NULL,lease_id=NULL,
                    input_cleanup_at=greatest(now(),put_until+interval '1 minute') WHERE id=?
            """, job.id)
            recordFailure()
            return@execute null
        }
        jdbc.update("""
            UPDATE media_objects SET lease_id=?,attempts=?,available_at=clock_timestamp()+interval '2 minutes'
            WHERE id=?
        """, token, job.attempts, job.id)
        jdbc.update("""
            INSERT INTO media_variants(media_id,generation,cleanup_at)
            VALUES (?,?,clock_timestamp()+interval '5 minutes')
        """, job.id, token)
        job
    }

    @Scheduled(fixedDelayString = "\${cookie.media.worker-delay:250}")
    fun processOne() {
        val job = claim() ?: return
        try {
            val result = processor.process(storage.read(incoming(job.id), job.size), job.type)
            val total = result.full.size.toLong() + result.thumbnail.size
            if (total > MediaLimits.MAX_OUTPUT) {
                fail(job)
                return
            }
            if (!holdsLease(job)) return
            storage.write(variant(job.id, job.token, "full"), result.full, result.contentType)
            if (!holdsLease(job)) return
            storage.write(variant(job.id, job.token, "thumbnail"), result.thumbnail, result.contentType)
            tx.executeWithoutResult {
                // Fence publication even when deletion or a retry occurred during either upload.
                val published = jdbc.update("""
                    UPDATE media_objects SET status='READY',ready_id=?,output_reservation=?,
                        available_at=NULL,lease_id=NULL,input_cleanup_at=greatest(now(),put_until+interval '1 minute')
                    WHERE id=? AND status='PROCESSING' AND lease_id=? AND available_at>clock_timestamp()
                """, job.token, total, job.id, job.token)
                if (published == 1) {
                    check(jdbc.update("""
                        UPDATE media_variants SET content_type=?,full_size=?,thumbnail_size=?,cleanup_at=NULL
                        WHERE media_id=? AND generation=?
                    """, result.contentType, result.full.size, result.thumbnail.size, job.id, job.token) == 1)
                }
            }
        } catch (_: InvalidPhoto) {
            fail(job)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Exception) {
            metrics.counter("cookie.media.process.failure").increment()
            // The one reserved output pair must be removed before a retry can write another.
            jdbc.update("""
                UPDATE media_variants SET cleanup_at=clock_timestamp()
                WHERE media_id=? AND generation=? AND cleanup_at IS NOT NULL
            """, job.id, job.token)
            if (job.attempts >= MAX_ATTEMPTS) fail(job) else {
                jdbc.update("""
                    UPDATE media_objects SET lease_id=NULL,available_at=clock_timestamp()+?*interval '1 second'
                    WHERE id=? AND lease_id=?
                """, 1 shl job.attempts, job.id, job.token)
            }
        }
    }

    private fun holdsLease(job: Job): Boolean = jdbc.queryForObject("""
        SELECT EXISTS(SELECT 1 FROM media_objects WHERE id=? AND lease_id=?
            AND available_at>clock_timestamp()+interval '30 seconds')
    """, Boolean::class.java, job.id, job.token) == true

    private fun fail(job: Job) {
        val changed = jdbc.update("""
            UPDATE media_objects SET status='FAILED',available_at=NULL,lease_id=NULL,
                input_cleanup_at=greatest(now(),put_until+interval '1 minute')
            WHERE id=? AND lease_id=?
        """, job.id, job.token)
        if (changed == 1) recordFailure()
    }

    private fun recordFailure() {
        val counter = metrics.counter("cookie.media.process.failed")
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                override fun afterCommit() = counter.increment()
            })
        } else counter.increment()
    }

    @Scheduled(fixedDelayString = "\${cookie.media.sweep-delay:30000}")
    fun sweep() {
        // Recheck the deadline on the UPDATE in case Nutrition pinned a photo in the meantime.
        tx.executeWithoutResult {
            erase(jdbc, """expire_at<=clock_timestamp() AND id IN (
                SELECT id FROM media_objects WHERE expire_at<=statement_timestamp()
                ORDER BY expire_at LIMIT 100 FOR UPDATE SKIP LOCKED)""")
        }
        // Keep receipts for at least 24h even after manual deletion. Account erasure is
        // irreversible, so its receipts can disappear as soon as physical cleanup finishes.
        jdbc.update("""
            DELETE FROM media_objects WHERE id IN (
                SELECT m.id FROM media_objects m WHERE status='DELETED' AND input_removed
                  AND (created_at<now()-interval '24 hours' OR EXISTS (
                        SELECT 1 FROM account_tombstones t WHERE t.account_id=m.owner_id))
                  AND NOT EXISTS (SELECT 1 FROM media_variants v WHERE v.media_id=m.id)
                LIMIT 200 FOR UPDATE SKIP LOCKED)
        """)
    }

    @Scheduled(fixedDelayString = "\${cookie.media.cleanup-delay:1000}")
    fun clean() {
        // Moving the deadline doubles as a crash-safe lease. S3 DELETE is idempotent.
        val incomingIds = jdbc.query("""
            WITH due AS (
                SELECT id FROM media_objects WHERE input_cleanup_at<=statement_timestamp()
                ORDER BY input_cleanup_at LIMIT 5 FOR UPDATE SKIP LOCKED
            )
            UPDATE media_objects m SET input_cleanup_at=clock_timestamp()+interval '2 minutes'
            FROM due WHERE m.id=due.id RETURNING m.id
        """, { rs, _ -> rs.getObject(1, UUID::class.java) })
        for (id in incomingIds) attemptCleanup {
            storage.delete(incoming(id))
            jdbc.update("UPDATE media_objects SET input_cleanup_at=NULL,input_removed=true WHERE id=?", id)
        }
        val variants = jdbc.query("""
            WITH due AS (
                SELECT media_id,generation FROM media_variants WHERE cleanup_at<=statement_timestamp()
                ORDER BY cleanup_at LIMIT 5 FOR UPDATE SKIP LOCKED
            )
            UPDATE media_variants v SET cleanup_at=clock_timestamp()+interval '2 minutes'
            FROM due WHERE v.media_id=due.media_id AND v.generation=due.generation
            RETURNING v.media_id,v.generation
        """, { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getObject(2, UUID::class.java) })
        for ((id, generation) in variants) attemptCleanup {
            val full = attemptCleanup { storage.delete(variant(id, generation, "full")) }
            val thumbnail = attemptCleanup { storage.delete(variant(id, generation, "thumbnail")) }
            if (!full || !thumbnail) return@attemptCleanup
            jdbc.update("""
                WITH removed AS (
                    DELETE FROM media_variants WHERE media_id=? AND generation=? AND cleanup_at IS NOT NULL
                    RETURNING generation
                )
                INSERT INTO retired_generations SELECT generation FROM removed ON CONFLICT DO NOTHING
            """, id, generation)
        }
        jdbc.update("""
            UPDATE media_objects SET output_reservation=0 WHERE id IN (
                SELECT m.id FROM media_objects m WHERE status IN ('DELETED','FAILED') AND output_reservation>0
                  AND NOT EXISTS (SELECT 1 FROM media_variants v WHERE v.media_id=m.id)
                LIMIT 200 FOR UPDATE SKIP LOCKED)
        """)
    }

    private fun advance(cursor: String?, next: String?) {
        // Concurrent workers may read the same page. A late response cannot advance a different page.
        jdbc.update("UPDATE ready_scan SET continuation_token=? WHERE continuation_token IS NOT DISTINCT FROM ?", next, cursor)
    }

    // A paused or timed-out writer may finish after the cleanup lease. Only delete
    // generations explicitly retired by this database, never unknown files.
    @Scheduled(fixedDelayString = "\${cookie.media.reconcile-delay:60000}")
    fun reconcile() {
        try {
            val cursor = jdbc.queryForObject("SELECT continuation_token FROM ready_scan", String::class.java)
            val page = try {
                storage.listReady(cursor, java.time.Instant.now().minusSeconds(3600))
            } catch (failure: InvalidListCursor) {
                advance(cursor, null)
                throw failure
            }
            val keys = page.keys.groupBy { UUID.fromString(it.split('/')[2]) }
            if (keys.isNotEmpty()) {
                val slots = keys.keys.joinToString(",") { "?" }
                val retired = jdbc.query("SELECT generation FROM retired_generations WHERE generation IN ($slots)",
                    { rs, _ -> rs.getObject(1, UUID::class.java) }, *keys.keys.toTypedArray())
                retired.flatMap { keys.getValue(it) }.forEach { key -> attemptCleanup { storage.delete(key) } }
            }
            if (!Thread.currentThread().isInterrupted) advance(cursor, page.nextToken)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Exception) {
            metrics.counter("cookie.media.reconcile.failure").increment()
        }
    }

    private fun attemptCleanup(action: () -> Unit): Boolean {
        if (Thread.currentThread().isInterrupted) return false
        return try {
            action()
            true
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (_: Exception) {
            metrics.counter("cookie.media.cleanup.failure").increment()
            false
        }
    }
}
