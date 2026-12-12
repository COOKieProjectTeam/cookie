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
    private val metrics = SimpleMeterRegistry()
    private fun worker() = MediaWorker(jdbc, tx, storage, PhotoProcessor(25_000_000), metrics)
    private val worker = worker()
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
        var page: (String?) -> ReadyPage = { ReadyPage(files.keys.filter { it.startsWith("ready/") }, null) }
        override fun listReady(token: String?, before: java.time.Instant) = page(token)
        var beforeRead: () -> Unit = {}
        var beforeVerify: () -> Unit = {}
        var beforeWrite: () -> Unit = {}
        var checkSigning: () -> Unit = {}
        var beforeDelete: (String) -> Unit = {}
        private fun outsideTransaction() = check(!TransactionSynchronizationManager.isActualTransactionActive())
        override fun signPut(key: String, type: String, size: Long, ttl: Duration): SignedPut {
            checkSigning()
            return SignedPut(key, emptyMap(), java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).plus(ttl))
        }
        override fun signGet(key: String, ttl: Duration): SignedGet {
            checkSigning()
            return SignedGet(key, java.time.Instant.now().plus(ttl))
        }
        val checks = java.util.concurrent.atomic.AtomicInteger()
        override fun verify(key: String, type: String, size: Long): Boolean {
            outsideTransaction()
            checks.incrementAndGet()
            beforeVerify()
            return files[key]?.size?.toLong() == size
        }
        override fun read(key: String, size: Long): ByteArray {
            outsideTransaction()
            beforeRead()
            return files.getValue(key)
        }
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

    private fun signatureExpiry(url: String): java.time.Instant {
        val params = java.net.URI(url).query.split("&").associate { it.substringBefore("=") to it.substringAfter("=") }
        val format = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssX")
        return java.time.Instant.from(format.parse(params.getValue("X-Amz-Date")))
            .plusSeconds(params.getValue("X-Amz-Expires").toLong())
    }

    private fun localSigner() = S3ObjectStorage(java.net.URI("http://127.0.0.1:1"), "us-east-1",
        "test-media", UUID.randomUUID().toString(), UUID.randomUUID().toString())

    @Test fun replayAdvertisesTheActualPutExpiryAfterLimitChange() {
        val key = UUID.randomUUID()
        val id = reserve(key = key)
        localSigner().use { signer ->
            val reduced = MediaService(jdbc, tx, signer, MediaLimits(signedSeconds = 10), Clock.systemUTC())
            val replay = reduced.create(account, key, "DISH_PHOTO", "image/png", image.size.toLong())
            assertEquals(id, replay.mediaId)
            assertEquals(signatureExpiry(replay.uploadUrl), replay.expiresAt.toInstant())
            assertEquals(true, jdbc.queryForObject("SELECT put_until>? FROM media_objects WHERE id=?",
                Boolean::class.java, replay.expiresAt, id))
        }
    }

    @Test fun bothReadLinksAreValidUntilAdvertisedExpiry() {
        val id = uploaded()
        worker.processOne()
        localSigner().use { signer ->
            val api = MediaService(jdbc, tx, signer, MediaLimits(), Clock.systemUTC())
            val photo = api.get(account, id)
            val expiry = minOf(signatureExpiry(requireNotNull(photo.url)), signatureExpiry(requireNotNull(photo.thumbnailUrl)))
            assertEquals(expiry, requireNotNull(photo.expiresAt).toInstant())
        }
    }

    private fun deletionEvent(owner: UUID, at: String = "2026-10-12T10:00:00Z", requested: String = at) =
        """{"event_id":"${UUID.randomUUID()}","event_type":"account.deletion.requested",
          "event_version":1,"aggregate_type":"account","aggregate_id":"$owner","producer":"identity",
          "occurred_at":"$at","payload":{"accountId":"$owner","deletionRequestId":"${UUID.randomUUID()}",
          "requestedAt":"$requested"}}""".toByteArray()

    @Test fun invalidEventTimestampsCannotEraseDataOrPoisonRedelivery() {
        val id = reserve()
        for (event in listOf(deletionEvent(account, "2026-10-12T10:00+02:00"),
            deletionEvent(account, requested = "+400000-01-01T10:00:00Z"))) {
            assertThrows(InvalidMediaEvent::class.java) { inbox.receive(MediaInbox.SUBJECT, event) }
        }
        assertEquals("PENDING", media.get(account, id).status)
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM inbox_events", Int::class.java))
    }

    @Test fun inboxRecordsConsumerAndEventTypeOnlyAfterCommit() {
        val event = deletionEvent(account)
        tx.executeWithoutResult { status ->
            inbox.receive(MediaInbox.SUBJECT, event)
            status.setRollbackOnly()
        }
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM inbox_events", Int::class.java))
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM account_tombstones", Int::class.java))
        repeat(2) { inbox.receive(MediaInbox.SUBJECT, event) }
        assertEquals("media-v1/account.deletion.requested", jdbc.queryForObject(
            "SELECT consumer_name || '/' || event_type FROM inbox_events", String::class.java))
    }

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

    @Test fun provisionalAttachmentHasItsOwnDayEvenWhenOrphansExpireEarlier() {
        val short = service(MediaLimits(orphanHours = 1))
        val id = reserve(short)
        storage.files[incoming(id)] = image
        short.complete(account, id)
        worker.processOne()
        short.resolve(account, listOf(id), "DISH_PHOTO", true)
        stack.owner.update("UPDATE media_objects SET expire_at=expire_at-interval '2 hours' WHERE id=?", id)
        worker.sweep()
        assertEquals("READY", short.get(account, id).status)
        assertEquals(true, jdbc.queryForObject(
            "SELECT expire_at BETWEEN now()+interval '21 hours' AND now()+interval '22 hours' FROM media_objects WHERE id=?",
            Boolean::class.java, id))
    }

    @Test fun rolledBackLeaseExhaustionDoesNotCountAFailure() {
        val id = uploaded()
        stack.owner.update("UPDATE media_objects SET attempts=6,lease_id=?,available_at=now() WHERE id=?", UUID.randomUUID(), id)
        fun failures() = metrics.find("cookie.media.process.failed").counter()?.count() ?: 0.0
        tx.executeWithoutResult { status ->
            worker.processOne()
            status.setRollbackOnly()
        }
        assertEquals("PROCESSING", media.get(account, id).status)
        assertEquals(0.0, failures())
        worker.processOne()
        assertEquals("FAILED", media.get(account, id).status)
        assertEquals(1.0, failures())
    }

    @Test fun expiredSixthLeaseAfterPartialWriteDoesNotAuthorizeAnotherAttempt() {
        val id = uploaded()
        stack.owner.update("UPDATE media_objects SET attempts=5 WHERE id=?", id)
        var reads = 0
        storage.beforeRead = { reads++ }
        var writes = 0
        storage.beforeWrite = { if (++writes == 2) throw InterruptedException() }
        Executors.newSingleThreadExecutor().use { it.submit { worker.processOne() }.get(5, TimeUnit.SECONDS) }
        assertEquals(1, storage.files.keys.count { it.startsWith("ready/") })
        stack.owner.update("UPDATE media_objects SET available_at=now() WHERE id=?", id)
        stack.owner.update("UPDATE media_variants SET cleanup_at=now() WHERE media_id=?", id)
        worker.clean()
        worker.processOne()
        assertEquals(1, reads)
        assertEquals("FAILED", media.get(account, id).status)
        assertEquals(true, jdbc.queryForObject("""
            SELECT attempts=6 AND input_cleanup_at IS NOT NULL AND lease_id IS NULL FROM media_objects WHERE id=?
        """, Boolean::class.java, id))
        assertTrue(storage.files.keys.none { it.startsWith("ready/") })
    }

    @Test fun failedFullDeletionStillErasesThumbnailAndKeepsReservationForRetry() {
        val id = uploaded()
        worker.processOne()
        media.delete(account, id)
        storage.beforeDelete = { if (it.endsWith("/full")) throw java.net.SocketTimeoutException() }
        worker.clean()
        assertTrue(storage.files.keys.none { it.endsWith("/thumbnail") })
        assertTrue(storage.files.keys.any { it.endsWith("/full") })
        assertEquals(true, jdbc.queryForObject("SELECT output_reservation>0 FROM media_objects WHERE id=?", Boolean::class.java, id))
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM retired_generations", Int::class.java))
        storage.beforeDelete = {}
        stack.owner.update("UPDATE media_variants SET cleanup_at=now() WHERE media_id=?", id)
        worker.clean()
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM retired_generations", Int::class.java))
        assertEquals(0L, jdbc.queryForObject("SELECT output_reservation FROM media_objects WHERE id=?", Long::class.java, id))
    }

    @Test fun staleProcessingFailureAfterDeleteIsNotCountedAsFailedPhoto() {
        val id = uploaded(byteArrayOf(1))
        storage.beforeRead = { media.delete(account, id) }
        worker.processOne()
        expect(404) { media.get(account, id) }
        assertEquals(0.0, metrics.find("cookie.media.process.failed").counter()?.count() ?: 0.0)
    }

    @Test fun storageTimeoutChargesVerificationAndRetryReusesTheSameReservation() {
        val id = reserve()
        storage.files[incoming(id)] = image
        storage.beforeVerify = { throw java.net.SocketTimeoutException() }
        assertThrows(java.net.SocketTimeoutException::class.java) { media.complete(account, id) }
        assertEquals("PENDING", media.get(account, id).status)
        storage.beforeVerify = {}
        assertEquals("PROCESSING", media.complete(account, id).status)
        assertEquals(2, jdbc.queryForObject("SELECT verification_attempts FROM media_objects WHERE id=?", Int::class.java, id))
        storage.beforeRead = { throw java.net.SocketTimeoutException() }
        worker.processOne()
        worker.clean()
        storage.beforeRead = {}
        stack.owner.update("UPDATE media_objects SET available_at=now() WHERE id=?", id)
        worker.processOne()
        assertEquals("READY", media.get(account, id).status)
    }

    @Test fun reconciliationResumesAfterEmptyPageRestartAndTransientListFailure() {
        val generation = UUID.randomUUID()
        val late = variant(UUID.randomUUID(), generation, "full")
        jdbc.update("INSERT INTO retired_generations VALUES (?)", generation)
        storage.files[late] = image
        val tokens = mutableListOf<String?>()
        storage.page = { token ->
            tokens.add(token)
            when {
                token == null -> ReadyPage(emptyList(), "next")
                tokens.size == 2 -> throw java.net.SocketTimeoutException()
                else -> ReadyPage(listOf(late), null)
            }
        }
        worker.reconcile()
        val restarted = worker()
        restarted.reconcile()
        restarted.reconcile()
        assertEquals(listOf(null, "next", "next"), tokens)
        assertTrue(late !in storage.files)
    }

    @Test fun invalidContinuationTokenRestartsTheScan() {
        val tokens = mutableListOf<String?>()
        storage.page = { token ->
            tokens.add(token)
            if (token != null) throw InvalidListCursor()
            ReadyPage(emptyList(), "expired")
        }
        repeat(3) { worker.reconcile() }
        assertEquals(listOf(null, "expired", null), tokens)
    }

    @Test fun expirySweepCannotCommitDuringLinkIssuance() {
        val id = uploaded()
        worker.processOne()
        stack.owner.update("UPDATE media_objects SET expire_at=clock_timestamp()+interval '1 second' WHERE id=?", id)
        storage.checkSigning = {
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).until {
                stack.owner.queryForObject("SELECT clock_timestamp()>=expire_at FROM media_objects WHERE id=?", Boolean::class.java, id) == true
            }
            Executors.newSingleThreadExecutor().use { it.submit { worker.sweep() }.get(5, TimeUnit.SECONDS) }
            assertEquals("READY", stack.owner.queryForObject("SELECT status FROM media_objects WHERE id=?", String::class.java, id))
        }
        media.get(account, id)
        worker.sweep()
        assertEquals("DELETED", stack.owner.queryForObject("SELECT status FROM media_objects WHERE id=?", String::class.java, id))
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
