package com.cookie.media

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

@Tag("integration")
class MediaLifecycleTest {
    private val stack = MediaTestStack.start()
    private val database = DriverManagerDataSource(stack.url, "media_app", "media-test-app")
    private val jdbc = JdbcTemplate(database)
    private val tx = TransactionTemplate(DataSourceTransactionManager(database))
    private val storage = Objects()
    private val worker = MediaWorker(jdbc, tx, storage, PhotoProcessor(25_000_000), SimpleMeterRegistry())
    private val account = UUID.randomUUID()
    private val image = ByteArrayOutputStream().use {
        ImageIO.write(BufferedImage(5, 6, BufferedImage.TYPE_INT_RGB), "png", it)
        it.toByteArray()
    }

    private fun service(limits: MediaLimits = MediaLimits()) = MediaService(jdbc, tx, storage, limits, Clock.systemUTC())
    private val media = service()
    private val inbox = MediaInbox(jdbc, tx, media, ObjectMapper())

    private class Objects : ObjectStorage {
        val files = mutableMapOf<String, ByteArray>()
        override fun listReady(token: String?, before: java.time.Instant) =
            ReadyPage(files.keys.filter { it.startsWith("ready/") }, null)
        var beforeWrite: () -> Unit = {}
        var checkSigning: () -> Unit = {}
        var beforeDelete: (String) -> Unit = {}
        private fun outsideTransaction() = check(!TransactionSynchronizationManager.isActualTransactionActive())
        override fun signPut(key: String, type: String, size: Long, ttl: Duration): SignedPut {
            checkSigning()
            return SignedPut(key, emptyMap())
        }
        override fun signGet(key: String, ttl: Duration): String {
            checkSigning()
            return key
        }
        val checks = java.util.concurrent.atomic.AtomicInteger()
        override fun verify(key: String, type: String, size: Long): Boolean {
            outsideTransaction()
            checks.incrementAndGet()
            return files[key]?.size?.toLong() == size
        }
        override fun read(key: String, size: Long): ByteArray = files.getValue(key)
        override fun write(key: String, content: ByteArray, type: String) {
            outsideTransaction()
            beforeWrite()
            files[key] = content
        }
        override fun delete(key: String) {
            outsideTransaction()
            beforeDelete(key)
            files.remove(key)
        }
    }

    private fun reserve(
        api: MediaService = media, owner: UUID = account, size: Long = image.size.toLong(), key: UUID = UUID.randomUUID(),
    ) = api.create(owner, key, "DISH_PHOTO", "image/png", size).mediaId

    private fun uploaded(bytes: ByteArray = image): UUID {
        val id = reserve(size = bytes.size.toLong())
        storage.files[incoming(id)] = bytes
        assertEquals("PROCESSING", media.complete(account, id).status)
        return id
    }

    private fun race(action: () -> UUID): List<UUID?> {
        val barrier = CyclicBarrier(6)
        return Executors.newFixedThreadPool(6).use { pool ->
            (1..6).map {
                pool.submit<UUID?> {
                    barrier.await()
                    try { action() } catch (rejected: MediaFailure) {
                        assertEquals(429, rejected.status)
                        null
                    }
                }
            }.map { it.get(20, TimeUnit.SECONDS) }
        }
    }

    private fun expect(status: Int, block: () -> Unit) =
        assertEquals(status, assertThrows(MediaFailure::class.java, block).status)

    @Test fun concurrentRetriesAndReservations() {
        val same = UUID.randomUUID()
        assertEquals(1, race { reserve(key = same) }.distinct().size)
        assertEquals(2, race { reserve() }.filterNotNull().size)
        assertEquals(3, jdbc.queryForObject("SELECT count(*) FROM media_objects", Int::class.java))
        expect(409) { reserve(size = 7, key = same) }
    }

    @Test fun concurrentConfirmationsBoundStorageChecksEvenWhenObjectIsMissing() {
        val id = reserve()
        repeat(5) { expect(409) { media.complete(account, id) } }
        val checked = race {
            try {
                media.complete(account, id)
                error("Missing object should not be confirmed")
            } catch (failure: MediaFailure) {
                if (failure.status != 409) throw failure
                id
            }
        }
        assertEquals(6, storage.checks.get())
        assertEquals(1, checked.filterNotNull().size)
        expect(429) { media.complete(account, id) }
        val uploaded = uploaded()
        repeat(10) { assertEquals("PROCESSING", media.complete(account, uploaded).status) }
        assertEquals(7, storage.checks.get())
    }

    @Test fun concurrentAccountsShareOneCapacityLimit() {
        val api = service(MediaLimits(projectBytes = MediaLimits.MAX_OUTPUT + 7))
        assertEquals(1, race { reserve(api, UUID.randomUUID(), 7) }.filterNotNull().size)
    }

    @Test fun deletionDoesNotRefundDailyBytesOrAttempts() {
        val api = service(MediaLimits(dailyBytes = 10))
        val id = reserve(api, size = 10)
        api.delete(account, id)
        api.delete(account, id)
        expect(429) { reserve(api, size = 1) }
        expect(429) { reserve(service(MediaLimits(perMinute = 1))) }
        expect(429) { reserve(service(MediaLimits(dailyUploads = 1))) }
        expect(429) { reserve(service(MediaLimits(storedBytes = MediaLimits.MAX_OUTPUT + 1)), size = 1) }
        expect(429) { reserve(service(MediaLimits(projectPerMinute = 1)), UUID.randomUUID()) }
        stack.owner.update("UPDATE media_objects SET created_at=now()-interval '25 hours'")
        reserve(api, size = 10)
    }

    private fun quotaFailure(limits: MediaLimits, size: Long = 1, owner: UUID = account): MediaFailure {
        val error = assertThrows(MediaFailure::class.java) { reserve(service(limits), owner, size) }
        assertEquals(429, error.status)
        return error
    }

    private fun MediaFailure.accountLimit(reason: String, limit: Long) {
        assertEquals("MEDIA_QUOTA_EXCEEDED", code)
        assertEquals(reason, details?.reason)
        assertEquals(limit, details?.limit)
    }

    private fun MediaFailure.waitsFor(seconds: Long) {
        val actual = retryAfterSeconds
        assertTrue(actual != null && actual in (seconds - 10)..seconds, "Expected about $seconds seconds, got $actual")
    }

    @Test fun validReservationSurvivesAChangeToFileSizeLimits() {
        val key = UUID.randomUUID()
        val accepted = reserve(size = 8, key = key)
        val reduced = service(MediaLimits(maxFileBytes = 5))
        assertEquals(accepted, reserve(reduced, size = 8, key = key))
        expect(413) { reserve(reduced, size = 8) }
    }

    @Test fun quotaRetrySelectsTheLatestDeadlineBeforeRoundingToSeconds() {
        val first = reserve(size = 1)
        reserve(size = 1)
        // The second receipt blocks the new file even after the first one frees a count slot.
        stack.owner.update("""
            UPDATE media_objects SET created_at=now()-interval '1 hour' +
                CASE WHEN id=? THEN interval '0 seconds' ELSE interval '1 millisecond' END
            WHERE owner_id=?
        """, first, account)
        val failure = quotaFailure(MediaLimits(dailyUploads = 2, dailyBytes = 2), size = 2)
        failure.accountLimit("DAILY_UPLOAD_BYTES", 2)
        failure.waitsFor(23 * 3600L + 1)
    }

    @Test fun quotaRetryWaitsForEnoughDailyBytesAndEveryOverlappingWindow() {
        for ((bytes, hoursAgo) in listOf(2L to 20, 3L to 11, 5L to 1)) {
            val id = reserve(size = bytes)
            media.delete(account, id)
            stack.owner.update("UPDATE media_objects SET created_at=now()-?*interval '1 hour' WHERE id=?", hoursAgo, id)
        }
        // One expired receipt restores the count, two free 5 bytes, all three are needed for 6.
        val count = quotaFailure(MediaLimits(dailyUploads = 3))
        count.accountLimit("DAILY_UPLOAD_COUNT", 3)
        count.waitsFor(4 * 3600L)
        val bytes = quotaFailure(MediaLimits(dailyBytes = 10), size = 5)
        bytes.accountLimit("DAILY_UPLOAD_BYTES", 10)
        bytes.waitsFor(13 * 3600L)
        quotaFailure(MediaLimits(dailyUploads = 3, dailyBytes = 10), size = 6).waitsFor(23 * 3600L)
    }

    @Test fun quotaRetryIncludesNewerProjectReservationsAcrossAccounts() {
        val first = reserve(size = 1)
        stack.owner.update("UPDATE media_objects SET created_at=now()-interval '35 seconds' WHERE id=?", first)
        reserve(owner = UUID.randomUUID(), size = 1)
        val rate = quotaFailure(MediaLimits(perMinute = 1))
        rate.accountLimit("UPLOAD_RATE", 1)
        rate.waitsFor(25)
        val project = quotaFailure(MediaLimits(projectPerMinute = 1), owner = UUID.randomUUID())
        assertEquals("MEDIA_CAPACITY_EXCEEDED", project.code)
        assertEquals(null, project.details)
        project.waitsFor(60)
        quotaFailure(MediaLimits(perMinute = 1, projectPerMinute = 1)).waitsFor(60)
    }

    @Test fun quotaRetryOmitsDeadlinesWhenSpaceOrActiveSlotsAreExhausted() {
        reserve(size = 1)
        val active = quotaFailure(MediaLimits(activeUploads = 1, projectPerMinute = 1))
        active.accountLimit("ACTIVE_UPLOADS", 1)
        assertEquals(null, active.retryAfterSeconds)
        val capacity = MediaLimits.MAX_OUTPUT + 1
        val storage = quotaFailure(MediaLimits(storedBytes = capacity, projectPerMinute = 1))
        storage.accountLimit("STORAGE_LIMIT", capacity)
        assertEquals(null, storage.retryAfterSeconds)
        val project = quotaFailure(MediaLimits(projectBytes = capacity, projectPerMinute = 1))
        assertEquals("MEDIA_CAPACITY_EXCEEDED", project.code)
        assertEquals(null, project.details)
        assertEquals(null, project.retryAfterSeconds)
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM media_objects", Int::class.java))
    }

    @Test fun unfinishedAndUnboundUploadsExpireWhileAttachedSurvives() {
        val first = uploaded()
        worker.processOne()
        val second = uploaded()
        worker.processOne()
        val pending = reserve()
        expect(409) { media.complete(account, pending) }
        expect(404) { media.resolve(account, listOf(first), "SAVED_DISH_PHOTO", true) }
        expect(404) { media.resolve(account, listOf(first, pending), "DISH_PHOTO", true) }
        // An authorization without a committed Nutrition transaction still expires.
        media.resolve(account, listOf(first, second), "DISH_PHOTO", true)
        val event = """{"event_id":"${UUID.randomUUID()}","event_type":"nutrition.media.attached",
          "event_version":1,"aggregate_version":1,"aggregate_type":"media_attachment","aggregate_id":"${UUID.randomUUID()}",
          "producer":"nutrition","occurred_at":"2026-10-12T10:00:00Z",
          "payload":{"userId":"$account","purpose":"DISH_PHOTO","mediaIds":["$second"]}}""".toByteArray()
        val unsupported = event.decodeToString().replace("\"aggregate_version\":1", "\"aggregate_version\":2")
        assertThrows(InvalidMediaEvent::class.java) { inbox.receive(MediaInbox.ATTACHED, unsupported.toByteArray()) }
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM inbox_events", Int::class.java))
        repeat(2) { inbox.receive(MediaInbox.ATTACHED, event) }
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM inbox_events", Int::class.java))
        stack.owner.update("UPDATE media_objects SET expire_at=now()-interval '1 minute' WHERE expire_at IS NOT NULL")
        worker.sweep()
        expect(404) { media.get(account, pending) }
        expect(404) { media.get(account, first) }
        assertEquals("READY", media.get(account, second).status)
        worker.clean()
        assertTrue(storage.files.containsKey(incoming(first)), "A signed PUT is still valid")
        assertEquals(2, storage.files.keys.count { it.startsWith("ready/") })
    }

    @Test fun badImageAndLostWriteDoNotBlockNextJob() {
        val bad = uploaded(byteArrayOf(1, 2, 3))
        worker.processOne()
        assertEquals("FAILED", media.get(account, bad).status)
        val retry = uploaded()
        storage.beforeWrite = { error("ambiguous response") }
        worker.processOne()
        assertEquals("PROCESSING", media.get(account, retry).status)
        storage.beforeWrite = {}
        val other = uploaded()
        worker.processOne()
        assertEquals("READY", media.get(account, other).status)
        worker.clean()
        stack.owner.update("UPDATE media_objects SET available_at=now() WHERE id=?", retry)
        worker.processOne()
        assertEquals("READY", media.get(account, retry).status)
    }

    @Test fun failedDeleteDoesNotBlockOtherObjectAndIsRetried() {
        val ids = listOf(uploaded(), uploaded())
        repeat(2) { worker.processOne() }
        ids.forEach { media.delete(account, it) }
        storage.beforeDelete = { if (it.contains(ids[0].toString())) error("timeout") }
        worker.clean()
        assertEquals(2, storage.files.keys.count { it.startsWith("ready/") })
        storage.beforeDelete = {}
        stack.owner.update("UPDATE media_variants SET cleanup_at=now() WHERE cleanup_at IS NOT NULL")
        worker.clean()
        assertTrue(storage.files.keys.none { it.startsWith("ready/") })
    }

    @Test fun deletionDuringWriteFencesPublicationAndErasesAfterRetry() {
        val id = uploaded()
        val event = """{"event_id":"${UUID.randomUUID()}","event_type":"account.deletion.requested",
          "event_version":1,"aggregate_type":"account","aggregate_id":"$account","producer":"identity",
          "occurred_at":"2026-10-12T10:00:00Z","payload":{"accountId":"$account",
          "deletionRequestId":"${UUID.randomUUID()}","requestedAt":"2026-10-12T10:00:00Z"}}""".toByteArray()
        storage.beforeWrite = { inbox.receive(MediaInbox.SUBJECT, event) }
        worker.processOne()
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM inbox_events", Int::class.java))
        assertEquals("DELETED", jdbc.queryForObject("SELECT status FROM media_objects WHERE id=?", String::class.java, id))
        expect(403) { reserve() }
        expect(403) { media.get(account, id) }
        assertThrows(DataAccessException::class.java) { jdbc.update("DELETE FROM account_tombstones") }
        assertThrows(DataAccessException::class.java) { jdbc.update("UPDATE media_objects SET owner_id=?", UUID.randomUUID()) }
        stack.owner.update("UPDATE media_variants SET cleanup_at=now() WHERE cleanup_at IS NOT NULL")
        stack.owner.update("UPDATE media_objects SET input_cleanup_at=now()")
        worker.clean()
        worker.sweep()
        assertTrue(storage.files.isEmpty())
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM media_objects", Int::class.java))
    }

    @Test fun deleteWaitsForPublicationAndSchedulesTheCommittedVariants() {
        val id = uploaded()
        val generation = UUID.randomUUID()
        jdbc.update("INSERT INTO media_variants(media_id,generation,cleanup_at) VALUES (?,?,now()+interval '5 minutes')", id, generation)
        Executors.newSingleThreadExecutor().use { pool ->
            val deleting = tx.execute {
                val publisher = jdbc.queryForObject("SELECT pg_backend_pid()", Int::class.java)!!
                jdbc.update("""
                    UPDATE media_objects SET status='READY',ready_id=?,available_at=NULL
                    WHERE id=?
                """, generation, id)
                jdbc.update("""
                    UPDATE media_variants SET content_type='image/jpeg',full_size=8,thumbnail_size=4,cleanup_at=NULL
                    WHERE media_id=?
                """, id)
                val attempt = pool.submit { media.delete(account, id) }
                org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).until {
                    stack.owner.queryForObject("""
                        SELECT EXISTS(SELECT 1 FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid)))
                    """, Boolean::class.java, publisher) == true
                }
                attempt
            }
            deleting.get(5, TimeUnit.SECONDS)
        }
        worker.clean()
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM media_variants", Int::class.java))
    }

    @Test fun noRetryWhilePreviousAttemptMayStillOccupySpace() {
        val id = uploaded()
        var writes = 0
        storage.beforeWrite = { if (++writes == 2) error("thumbnail failure") }
        worker.processOne()
        assertEquals(1, storage.files.keys.count { it.startsWith("ready/") })
        stack.owner.update("UPDATE media_objects SET available_at=now() WHERE id=?", id)
        worker.processOne()
        assertEquals("PROCESSING", media.get(account, id).status)
        worker.clean()
        worker.processOne()
        assertEquals("READY", media.get(account, id).status)
        assertEquals(2, storage.files.keys.count { it.startsWith("ready/") })
    }

    @Test fun signingIsSerializedWithDeletion() {
        storage.checkSigning = { check(TransactionSynchronizationManager.isActualTransactionActive()) }
        val id = uploaded()
        worker.processOne()
        assertEquals("READY", media.get(account, id).status)
    }

    @Test fun delayedWriteAfterCleanupIsCollectedWithoutTouchingOtherGenerations() {
        val id = uploaded()
        storage.beforeWrite = {
            media.delete(account, id)
            stack.owner.update("UPDATE media_variants SET cleanup_at=now()")
            worker.clean()
        }
        worker.processOne()
        val forgotten = storage.files.keys.single { it.startsWith("ready/") }
        val unrelated = variant(id, UUID.randomUUID(), "full")
        storage.files[unrelated] = image
        worker.reconcile()
        assertTrue(forgotten !in storage.files)
        assertTrue(unrelated in storage.files)
    }
}
