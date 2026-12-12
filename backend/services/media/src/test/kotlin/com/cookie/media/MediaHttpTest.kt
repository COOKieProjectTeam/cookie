package com.cookie.media

import com.cookie.media.client.MediaClient
import com.cookie.media.client.generated.model.ResolveMediaRequest
import com.cookie.mobile.MediaProblem
import com.cookie.mobile.MediaRequestException
import com.cookie.mobile.mediaCall
import com.cookie.mobile.PhotoTransferException
import com.cookie.mobile.PhotoTransfers
import com.cookie.mobile.generated.api.MediaApi
import com.cookie.mobile.generated.model.MediaError
import com.cookie.mobile.generated.model.MediaUploadRequest
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import io.ktor.client.engine.cio.CIO
import io.ktor.util.reflect.typeInfo
import io.nats.client.Nats
import io.nats.client.api.ConsumerConfiguration
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.util.Date
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.imageio.ImageIO

/** Real Media JVM, PostgreSQL runtime grants, MinIO and JetStream. Only Identity is simulated. */
@Tag("integration")
@ActiveProfiles("test")
@DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class MediaHttpTest {
    @LocalServerPort private var port: Int = 0
    @Autowired private lateinit var mapper: ObjectMapper
    @Autowired private lateinit var metrics: MeterRegistry
    @Autowired private lateinit var auth: MediaAuth
    @Autowired private lateinit var messaging: MediaMessaging

    private val origin: URI get() = URI.create("http://127.0.0.1:$port")
    private val image = ByteArrayOutputStream().use { out ->
        ImageIO.write(BufferedImage(600, 400, BufferedImage.TYPE_INT_RGB), "png", out)
        out.toByteArray()
    }
    private val body = """{"purpose":"DISH_PHOTO","contentType":"image/png","sizeBytes":${image.size}}"""

    private fun assertError(response: HttpResponse<String>, status: Int, code: String, details: Boolean = false): JsonNode {
        assertEquals(status, response.statusCode())
        val json = mapper.readTree(response.body())
        val fields = if (details) setOf("code", "requestId", "details") else setOf("code", "requestId")
        assertEquals(fields, json.properties().map { it.key }.toSet())
        assertEquals(code, json.path("code").stringValue())
        val requestId = response.headers().firstValue("X-Request-Id").orElseThrow()
        assertEquals(UUID.fromString(requestId).toString(), requestId)
        assertEquals(requestId, json.path("requestId").stringValue())
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"))
        return json
    }

    @Test fun `media errors identify the same request at the filter and controller boundaries`() {
        val token = access(id())
        val key = UUID.randomUUID()
        val denied = send("POST", UPLOADS, body = body, key = key)
        assertError(denied, 401, "UNAUTHORIZED")
        assertEquals("Bearer", denied.headers().firstValue("WWW-Authenticate").orElseThrow())
        assertError(send("POST", UPLOADS, token, "{", key), 400, "INVALID_INPUT")
        assertError(send("GET", "/v1/media/${id()}", token), 404, "MEDIA_NOT_FOUND")
        assertError(send("POST", RESOLVE, workload(caller = "other"), batch(id()), delegated = token), 403, "ACCESS_DENIED")
        val supplied = UUID.randomUUID().toString()
        val response = send("POST", UPLOADS, token, body + " ".repeat(16384), key, requestId = supplied)
        assertError(response, 413, "PAYLOAD_TOO_LARGE")
        assertEquals(supplied, response.headers().firstValue("X-Request-Id").orElseThrow())
        assertError(send("POST", RESOLVE, workload(), " ".repeat(16385), delegated = token), 413, "PAYLOAD_TOO_LARGE")
    }

    @Test fun rejectsAbbreviatedPathIdentifiers() {
        val token = access(id())
        val path = "/v1/media/1-2-3-4-5"
        assertError(send("GET", path, token), 400, "INVALID_INPUT")
        assertError(send("DELETE", path, token), 400, "INVALID_INPUT")
        assertError(send("POST", "$path/complete", token), 400, "INVALID_INPUT")
    }

    @Test fun resolveOnlyAcceptsCanonicalDistinctUuidBatches() {
        val token = access(id())
        val one = id()
        fun resolve(ids: List<String>) = send("POST", RESOLVE, workload(), mapper.writeValueAsString(mapOf(
            "mediaIds" to ids, "purpose" to "DISH_PHOTO", "attach" to false,
        )), delegated = token)
        val valid = List(100) { id().toString().uppercase() }
        assertEquals(200, resolve(valid).statusCode())
        for (invalid in listOf(valid + one.toString(), listOf(one.toString(), one.toString().uppercase()),
            listOf("AAAAAAAAAAAAAAAAAAAAAA=="), listOf("AAAAAAAAAAAAAAAAAAAAAA"))) {
            assertError(resolve(invalid), 400, "INVALID_INPUT")
        }
    }

    @Test fun readinessRequiresMigrationAndUpgradePreservesReceiptsAndRuntimeRestrictions() {
        awaitReady()
        val old = MediaTestStack.start("1")
        val runtime = org.springframework.jdbc.core.JdbcTemplate(
            org.springframework.jdbc.datasource.DriverManagerDataSource(old.url, "media_app", "media-test-app"))
        val probe = RuntimeController(runtime, auth, messaging)
        val event = id()
        runtime.update("INSERT INTO inbox_events(event_id) VALUES (?)", event)
        runtime.update("""
            INSERT INTO media_objects(id,owner_id,request_key,purpose,input_type,input_size,status,
                put_until,expire_at,output_reservation)
            VALUES (?,?,?,'DISH_PHOTO','image/png',42,'PENDING',now()+interval '5 minutes',
                now()+interval '20 minutes',2097152)
        """, id(), id(), id())
        assertEquals(503, probe.getReadiness().statusCode.value())
        val flyway = org.flywaydb.core.Flyway.configure().dataSource(requireNotNull(old.owner.dataSource)).load()
        assertEquals(1, flyway.migrate().migrationsExecuted)
        assertEquals(0, flyway.migrate().migrationsExecuted)
        old.owner.execute("SELECT media_apply_runtime_grants()")
        assertEquals(200, probe.getReadiness().statusCode.value())
        assertEquals(1, runtime.queryForObject("SELECT count(*) FROM media_objects WHERE status='PENDING'", Int::class.java))
        assertEquals(1, runtime.queryForObject("SELECT count(*) FROM inbox_events WHERE event_id=? AND event_type IS NULL",
            Int::class.java, event))
        runtime.update("INSERT INTO inbox_events(event_id) VALUES (?)", id())
        assertEquals(1, runtime.update("UPDATE ready_scan SET continuation_token='next'"))
        for (sql in listOf("DELETE FROM ready_scan", "DELETE FROM retired_generations", "DELETE FROM inbox_events",
            "UPDATE inbox_events SET event_type=NULL", "SELECT * FROM flyway_schema_history",
            "SELECT media_apply_runtime_grants()", "UPDATE media_objects SET owner_id=gen_random_uuid()")) {
            org.junit.jupiter.api.Assertions.assertThrows(org.springframework.dao.DataAccessException::class.java) {
                runtime.execute(sql)
            }
        }
    }

    @Test fun readinessRejectsDeliveryWithoutRetries() {
        awaitReady()
        Nats.connect(stack.natsUrl).use { connection ->
            val management = connection.jetStreamManagement()
            val stream = MediaMessaging.STREAM
            val original = management.getConsumerInfo(stream, MediaMessaging.DURABLE).consumerConfiguration
            try {
                management.addOrUpdateConsumer(stream, ConsumerConfiguration.builder(original).maxDeliver(1).build())
                assertEquals(503, send("GET", "/readyz").statusCode())
                assertEquals(200, send("GET", "/healthz").statusCode())
            } finally {
                management.addOrUpdateConsumer(stream, original)
            }
        }
        awaitReady()
    }

    @Test fun `spent verification attempts do not advertise a time to retry`() {
        val token = access(id())
        val mediaId = reserve(token, id()).path("mediaId").stringValue()
        val path = "/v1/media/$mediaId/complete"
        repeat(6) { assertError(send("POST", path, token), 409, "UPLOAD_NOT_VERIFIED") }
        val denied = send("POST", path, token)
        assertError(denied, 429, "VERIFICATION_LIMIT_EXCEEDED")
        assertTrue(denied.headers().firstValue("Retry-After").isEmpty)
    }

    @Test fun `media body limit is enforced before parsing even with an invalid request id`() {
        val chunked = HttpRequest.newBuilder(origin.resolve(UPLOADS)).timeout(TIMEOUT)
            .header("Content-Type", "application/json").header("X-Request-Id", "bad-id")
            .POST(HttpRequest.BodyPublishers.ofInputStream { ByteArray(16385).inputStream() })
            .build()
        assertError(http.send(chunked, HttpResponse.BodyHandlers.ofString()), 413, "PAYLOAD_TOO_LARGE")
    }

    @Test
    fun `rejects invalid metadata and credentials before reserving capacity`() {
        val user = id()
        val key = UUID.randomUUID()
        val token = access(user)
        assertEquals(200, send("GET", "/healthz").statusCode())
        awaitReady()
        assertEquals(401, send("POST", UPLOADS, body = body, key = key).statusCode())
        assertEquals(401, send("POST", UPLOADS, access(user, "other"), body, key).statusCode())
        assertEquals(401, send("POST", UPLOADS, workload(), body, key).statusCode())
        assertEquals(400, send("POST", UPLOADS, token, body).statusCode())
        assertEquals(413, send("POST", UPLOADS, token, body + " ".repeat(16_384), key).statusCode())
        assertEquals(413, send("POST", UPLOADS, token, body.replace(image.size.toString(), "10485761"), key).statusCode())
        for (invalid in listOf(
            body.replace("DISH_PHOTO", "RECIPE_PHOTO"),
            body.replace("image/png", "image/gif"),
            body.replace(image.size.toString(), "0"),
            body.replace(image.size.toString(), "2.5"),
            body.replace(image.size.toString(), "\"1024\""),
            body.replace("}", ""","ownerId":"${id()}"}"""),
        )) {
            assertEquals(400, send("POST", UPLOADS, token, invalid, key).statusCode(), invalid)
        }
        assertEquals(0, stack.owner.queryForObject("SELECT count(*) FROM media_objects WHERE owner_id=?", Int::class.java, user))
    }

    @Test
    fun `owner uploads directly and reads only processed variants while another account cannot access them`() {
        awaitReady()
        val owner = access(id())
        val stranger = access(id())
        val key = UUID.randomUUID()
        val initial = reserve(owner, key)
        val mediaId = UUID.fromString(initial.path("mediaId").stringValue())
        val path = "/v1/media/$mediaId"
        assertEquals(mediaId.toString(), reserve(owner, key).path("mediaId").stringValue())
        assertEquals(409, send("POST", UPLOADS, owner, body.replace("DISH_PHOTO", "SAVED_DISH_PHOTO"), key).statusCode())
        assertEquals(404, send("GET", path, stranger).statusCode())
        assertEquals(404, send("DELETE", path, stranger).statusCode())
        assertEquals(404, send("POST", "$path/complete", stranger).statusCode())
        val pending = mapper.readTree(send("GET", path, owner).body())
        assertEquals("PENDING", pending.path("status").stringValue())
        assertFalse(pending.hasNonNull("url"))
        assertEquals(409, send("POST", "$path/complete", owner).statusCode())
        upload(initial)
        assertEquals(200, send("POST", "$path/complete", owner).statusCode())
        await().atMost(Duration.ofSeconds(20)).until {
            mapper.readTree(send("GET", path, owner).body()).path("status").asString() == "READY"
        }
        val completed = send("POST", "$path/complete", owner)
        assertEquals(200, completed.statusCode())
        val ready = mapper.readTree(completed.body())
        assertEquals("READY", ready.path("status").stringValue())
        for ((field, maxSide) in mapOf("url" to 1280, "thumbnailUrl" to 320)) {
            val url = URI.create(ready.path(field).stringValue())
            assertEquals(s3.endpoint.port, url.port)
            val download = http.send(HttpRequest.newBuilder(url).GET().timeout(TIMEOUT).build(), HttpResponse.BodyHandlers.ofByteArray())
            assertEquals(200, download.statusCode())
            val photo = ImageIO.read(download.body().inputStream())
            assertTrue(photo.width in 1..maxSide && photo.height in 1..maxSide)
        }
        assertEquals(404, send("GET", path, stranger).statusCode())
        val client = MediaClient(origin, allowLocalHttp = true)
        val attach = ResolveMediaRequest(listOf(mediaId), ResolveMediaRequest.Purpose.DISH_PHOTO, true)
        assertEquals(mediaId, client.resolve(attach, workload(), owner, null).items.single().id)
        assertTrue(client.resolve(attach.copy(attach = false), workload(), stranger, null).items.isEmpty())
        assertEquals(404, send("POST", RESOLVE, workload(), batch(mediaId), delegated = stranger).statusCode())
        val wrongPurpose = batch(mediaId).replace("DISH_PHOTO", "SAVED_DISH_PHOTO")
        assertEquals(404, send("POST", RESOLVE, workload(), wrongPurpose, delegated = owner).statusCode())
        assertEquals(204, send("DELETE", path, owner).statusCode())
        assertEquals(404, send("GET", path, owner).statusCode())
    }

    @Test
    fun `only the Nutrition commit confirms a provisional attachment via JetStream and diary reads resolve signed photos`() {
        awaitReady()
        val user = id()
        val owner = access(user)
        val permission = reserve(owner, UUID.randomUUID())
        val mediaId = UUID.fromString(permission.path("mediaId").stringValue())
        val path = "/v1/media/$mediaId"
        upload(permission)
        assertEquals(200, send("POST", "$path/complete", owner).statusCode())
        await().atMost(TIMEOUT).until {
            mapper.readTree(send("GET", path, owner).body()).path("status").asString() == "READY"
        }
        fun retained() = stack.owner.queryForObject(
            "SELECT expire_at IS NULL FROM media_objects WHERE id=? AND status='READY'", Boolean::class.java, mediaId,
        ) == true
        assertFalse(retained())

        NutritionProcess(stack, origin, jwks(identity), workload(caller = "mobile_bff")).use { nutrition ->
            val meal = """
                {"clientGeneratedId":"${UUID.randomUUID()}","localDate":"2026-10-21","eatenAt":"2026-10-21T12:00:00Z",
                 "timezone":"Europe/Moscow","dishes":[{"name":"Lunch","mediaIds":["$mediaId"],"items":[
                 {"source":{"type":"MANUAL"},"name":"Food","baseUnit":"G","amount":{"value":150,"unit":"G"},
                  "nutritionPer100":{"calories":100,"proteinG":10}}]}]}
            """.trimIndent()
            fun create(token: String) = send("POST", "/v1/diary/meals", token, meal, base = nutrition.origin)
            fun day() = send("GET", "/v1/diary/days/2026-10-21", owner, base = nutrition.origin)
            assertEquals(401, create(workload()).statusCode())
            assertEquals(503, create(owner).statusCode())
            nutrition.setWorkload(workload())
            val denied = create(access(id()))
            assertEquals(400, denied.statusCode())
            assertEquals("INVALID_MEDIA", mapper.readTree(denied.body()).path("code").stringValue())
            assertEquals(0, nutrition.jdbc.queryForObject("SELECT count(*) FROM outbox_events", Int::class.java))
            assertFalse(retained())

            val created = create(owner)
            assertEquals(201, created.statusCode())
            val dish = mapper.readTree(created.body()).at("/meal/dishes/0")
            assertEquals(mediaId.toString(), dish.at("/photos/0/id").stringValue())
            val eventId = nutrition.jdbc.queryForObject(
                "SELECT event_id FROM outbox_events WHERE user_id=? AND subject=?", UUID::class.java, user, MediaInbox.ATTACHED,
            )
            await().atMost(TIMEOUT).until {
                nutrition.jdbc.queryForObject(
                    "SELECT published_at IS NOT NULL FROM outbox_events WHERE event_id=?", Boolean::class.java, eventId,
                ) == true && stack.owner.queryForObject(
                    "SELECT count(*) FROM inbox_events WHERE event_id=?", Int::class.java, eventId,
                ) == 1 && retained()
            }
            // Failed authorization on a later read must not replay a link from the create response.
            nutrition.setWorkload(workload(audience = "progress"))
            val degraded = day()
            assertEquals(200, degraded.statusCode())
            val withoutLinks = mapper.readTree(degraded.body()).at("/meals/0/dishes/0")
            assertEquals(mediaId.toString(), withoutLinks.at("/mediaIds/0").stringValue())
            assertTrue(withoutLinks.path("photos").isEmpty)

            nutrition.setWorkload(workload())
            val response = day()
            assertEquals(200, response.statusCode())
            val photo = mapper.readTree(response.body()).at("/meals/0/dishes/0/photos/0")
            assertEquals(mediaId.toString(), photo.path("id").stringValue())
            for ((variant, width) in mapOf("url" to 600, "thumbnailUrl" to 320)) {
                val url = URI.create(photo.path(variant).stringValue())
                assertEquals(s3.endpoint.port, url.port)
                val request = HttpRequest.newBuilder(url).timeout(TIMEOUT).GET().build()
                val download = http.send(request, HttpResponse.BodyHandlers.ofByteArray())
                assertEquals(200, download.statusCode())
                assertEquals(width, ImageIO.read(download.body().inputStream()).width)
            }
        }
    }

    @Test
    fun `generated mobile API and isolated photo client exchange directly with MinIO`() = runBlocking<Unit> {
        val engine = CIO.create()
        try {
            val api = MediaApi(baseUrl = "$origin/v1", httpClientEngine = engine)
            api.setBearerToken(access(id()))
            val request = MediaUploadRequest(
                MediaUploadRequest.ContentType.IMAGE_SLASH_PNG, MediaUploadRequest.Purpose.DISH_PHOTO, image.size.toLong(),
            )
            val uploadKey = UUID.randomUUID()
            val upload = api.createMediaUpload(uploadKey.toString(), request)
            assertEquals(201, upload.status)
            val permission = upload.body()
            PhotoTransfers(s3.endpoint.toString(), allowLoopbackHttp = true).use { transfers ->
                val extra = permission.uploadHeaders + ("Authorization" to "Bearer invalid")
                val wrongOrigin = permission.uploadUrl.replace(s3.endpoint.toString(), origin.toString())
                for (bad in listOf(
                    permission.copy(uploadUrl = wrongOrigin),
                    permission.copy(uploadHeaders = extra),
                    permission.copy(uploadHeaders = permission.uploadHeaders + ("Content-Length" to "1")),
                )) {
                    val error = runCatching { transfers.upload(bad, image) }.exceptionOrNull()
                    assertTrue(error is PhotoTransferException && error.httpStatus == null)
                    assertFalse(error.toString().contains("X-Amz-"))
                }
                transfers.upload(permission, image)
                // Simulate losing the first response. The conditional retry must not replace the bytes.
                val replay = api.createMediaUpload(uploadKey.toString(), request).body()
                assertEquals(permission.mediaId, replay.mediaId)
                val conflict = runCatching { transfers.upload(replay, image.reversedArray()) }.exceptionOrNull()
                assertEquals(412, (conflict as PhotoTransferException).httpStatus)
                assertFalse(conflict.stackTraceToString().contains("X-Amz-"))
                val completed = api.completeMediaUpload(permission.mediaId)
                assertEquals(200, completed.status)
                var photo = completed.body()
                withTimeout(15_000) {
                    while (photo.status == "PROCESSING") {
                        delay(100)
                        photo = api.getMedia(permission.mediaId).body()
                    }
                }
                assertEquals("READY", photo.status)
                val full = transfers.download(requireNotNull(photo.url))
                val thumb = transfers.download(requireNotNull(photo.thumbnailUrl))
                assertEquals(600, ImageIO.read(full.inputStream()).width)
                assertEquals(320, ImageIO.read(thumb.inputStream()).width)
                assertEquals(204, api.deleteMedia(permission.mediaId).status)
            }
        } finally {
            engine.close()
        }
    }

    @Test
    fun `matching size and MIME headers alone do not release an invalid photo`() {
        val token = access(id())
        val permission = reserve(token, UUID.randomUUID())
        val mediaId = UUID.fromString(permission.path("mediaId").stringValue())
        val path = "/v1/media/$mediaId"
        upload(permission, ByteArray(image.size))
        assertEquals(200, send("POST", "$path/complete", token).statusCode())
        await().atMost(TIMEOUT).until {
            mapper.readTree(send("GET", path, token).body()).path("status").asString() == "FAILED"
        }
        val failed = mapper.readTree(send("POST", "$path/complete", token).body())
        assertEquals("FAILED", failed.path("status").stringValue())
        assertFalse(failed.hasNonNull("url") || failed.hasNonNull("thumbnailUrl"))
        assertEquals(404, send("POST", RESOLVE, workload(), batch(mediaId), delegated = token).statusCode())
    }

    @Test
    fun `mobile receives a quota code on the 31st reservation in a rolling day`() = runBlocking<Unit> {
        val user = id()
        // Previous attempts are spaced out and deleted, so only the daily count can block this request.
        stack.owner.update("""
            INSERT INTO media_objects(id,owner_id,request_key,purpose,input_type,input_size,status,
                created_at,put_until,output_reservation,input_removed)
            SELECT gen_random_uuid(),?,gen_random_uuid(),'DISH_PHOTO','image/png',1,'DELETED',
                now()-n*interval '10 minutes',now()-n*interval '10 minutes'+interval '5 minutes',0,true
            FROM generate_series(1,29) AS n
        """, user)
        val engine = CIO.create()
        try {
            val api = MediaApi(baseUrl = "$origin/v1", httpClientEngine = engine)
            api.setBearerToken(access(user))
            val input = MediaUploadRequest(
                MediaUploadRequest.ContentType.IMAGE_SLASH_PNG, MediaUploadRequest.Purpose.DISH_PHOTO, image.size.toLong(),
            )
            val key = UUID.randomUUID().toString()
            val last = api.createMediaUpload(key, input)
            assertEquals(201, last.status)
            assertEquals(last.body().mediaId, api.createMediaUpload(key, input).body().mediaId)
            val nextKey = UUID.randomUUID().toString()
            val denied = api.createMediaUpload(nextKey, input)
            assertEquals(429, denied.status)
            val error = denied.typedBody<MediaError>(typeInfo<MediaError>())
            assertEquals("MEDIA_QUOTA_EXCEEDED", error.code)
            assertEquals("DAILY_UPLOAD_COUNT", error.details?.reason)
            assertEquals(30L, error.details?.limit)
            assertEquals(error.requestId, denied.response.headers["X-Request-Id"])
            // The oldest reservation is 290 minutes old. It must leave the rolling 24-hour window.
            assertTrue(denied.response.headers["Retry-After"]!!.toLong() in 68_970L..69_000L)
            val clientError = runCatching { mediaCall { api.createMediaUpload(nextKey, input) } }.exceptionOrNull()
            assertTrue(clientError is MediaRequestException)
            clientError as MediaRequestException
            assertEquals(MediaProblem.DAILY_UPLOAD_COUNT, clientError.problem)
            assertEquals(429, clientError.httpStatus)
            assertTrue(requireNotNull(clientError.retryAfterSeconds) in 68_970L..69_000L)
            assertEquals(UUID.fromString(requireNotNull(clientError.requestId)).toString(), clientError.requestId)
            assertEquals(30, stack.owner.queryForObject("SELECT count(*) FROM media_objects WHERE owner_id=?", Int::class.java, user))

            stack.owner.update("""
                UPDATE media_objects SET created_at=now()-interval '25 hours'
                WHERE id=(SELECT id FROM media_objects WHERE owner_id=? ORDER BY created_at LIMIT 1)
            """, user)
            assertEquals(201, api.createMediaUpload(nextKey, input).status)
        } finally {
            engine.close()
        }
    }

    @Test
    fun `reservations consume the pending limit even if the client never contacts storage`() {
        val user = id()
        val token = access(user)
        repeat(3) { reserve(token, UUID.randomUUID()) }
        val denied = send("POST", UPLOADS, token, body, UUID.randomUUID())
        assertEquals(429, denied.statusCode())
        val json = assertError(denied, 429, "MEDIA_QUOTA_EXCEEDED", details = true)
        assertEquals("ACTIVE_UPLOADS", json.at("/details/reason").stringValue())
        assertEquals(3L, json.at("/details/limit").longValue())
        assertTrue(denied.headers().firstValue("Retry-After").isEmpty)
        assertEquals(3, stack.owner.queryForObject("SELECT count(*) FROM media_objects WHERE owner_id=?", Int::class.java, user))
    }

    @Test
    fun `internal operation checks the workload audience lifetime caller and delegated user`() {
        val token = access(id())
        val input = batch(UUID.randomUUID()).replace("true", "false")
        fun resolve(credential: String?, delegated: String? = token, request: String = input) =
            send("POST", RESOLVE, credential, request, delegated = delegated).statusCode()
        assertEquals(401, resolve(null))
        assertEquals(401, resolve(token))
        assertEquals(401, resolve(workload(audience = "progress")))
        assertEquals(401, resolve(workload(lifetime = 600)))
        assertEquals(403, resolve(workload(caller = "mobile_bff")))
        assertEquals(403, resolve(workload(), null))
        assertEquals(403, resolve(workload(), workload()))
        assertEquals(400, resolve(workload(), request = input.replace(Regex("\\[.*?]"), "[]")))
        assertEquals(200, resolve(workload()))
    }

    @Test
    fun `JetStream deletion blocks stale JWT access and reservations after redelivery`() {
        awaitReady()
        fun count(name: String) = metrics.find("cookie.media.inbox.$name").counter()?.count() ?: 0.0
        val duplicates = count("duplicate")
        val processed = count("processed")
        val user = id()
        val token = access(user)
        val mediaId = reserve(token, UUID.randomUUID()).path("mediaId").stringValue()
        val eventId = id()
        val instant = Instant.now()
        val event = mapper.writeValueAsBytes(mapOf(
            "event_id" to eventId, "event_type" to "account.deletion.requested", "event_version" to 1,
            "occurred_at" to instant, "producer" to "identity", "aggregate_type" to "account", "aggregate_id" to user,
            "payload" to mapOf("accountId" to user, "deletionRequestId" to id(), "requestedAt" to instant),
        ))
        Nats.connect(stack.natsUrl).use { connection ->
            repeat(2) { connection.jetStream().publish("cookie.events.account.deletion.requested.v1", event) }
        }
        await().atMost(TIMEOUT).until {
            stack.owner.queryForObject("SELECT count(*) FROM account_tombstones WHERE account_id=?", Int::class.java, user) == 1
        }
        assertTrue(send("GET", "/v1/media/$mediaId", token).statusCode() in setOf(403, 404))
        assertEquals(403, send("POST", UPLOADS, token, body, UUID.randomUUID()).statusCode())
        assertEquals(1, stack.owner.queryForObject("SELECT count(*) FROM inbox_events WHERE event_id=?", Int::class.java, eventId))
        await().atMost(Duration.ofSeconds(5)).until { count("duplicate") == duplicates + 1 }
        assertEquals(processed + 1, count("processed"))
    }

    private fun awaitReady() = await().atMost(TIMEOUT).until { send("GET", "/readyz").statusCode() == 200 }

    private fun batch(id: UUID) = """{"mediaIds":["$id"],"purpose":"DISH_PHOTO","attach":true}"""

    private fun reserve(token: String, key: UUID): JsonNode {
        val response = send("POST", UPLOADS, token, body, key)
        assertEquals(201, response.statusCode())
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"))
        return mapper.readTree(response.body())
    }

    private fun upload(permission: JsonNode, payload: ByteArray = image) {
        assertEquals("PUT", permission.path("uploadMethod").stringValue())
        val url = URI.create(permission.path("uploadUrl").stringValue())
        assertEquals(s3.endpoint.port, url.port)
        val request = HttpRequest.newBuilder(url).timeout(TIMEOUT).PUT(HttpRequest.BodyPublishers.ofByteArray(payload))
        permission.path("uploadHeaders").properties().forEach { (name, value) ->
            // The JDK HTTP client derives Content-Length from the byte array.
            if (!name.equals("Content-Length", true)) request.header(name, value.stringValue())
        }
        assertEquals(200, http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode())
    }

    private fun send(
        method: String, path: String, token: String? = null, body: String? = null, key: UUID? = null, delegated: String? = null,
        base: URI = origin, requestId: String? = null,
    ): HttpResponse<String> {
        val request = HttpRequest.newBuilder(base.resolve(path)).timeout(TIMEOUT)
        requestId?.let { request.header("X-Request-Id", it) }
        token?.let { request.header("Authorization", "Bearer $it") }
        delegated?.let { request.header("X-Cookie-User-Token", it) }
        key?.let { request.header("Idempotency-Key", it.toString()) }
        if (body != null) request.header("Content-Type", "application/json")
        val publisher = body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody()
        return http.send(request.method(method, publisher).build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun id() = UUID.fromString("019a0000-0000-7000-8000-${UUID.randomUUID().toString().takeLast(12)}")

    private fun access(user: UUID, audience: String = "cookie-api") =
        sign(identity, "at+jwt", "https://api.cookie.app", audience, user.toString(), 120)

    private fun workload(caller: String = "nutrition", audience: String = "media", lifetime: Long = 120) =
        sign(workloadKey, "workload+jwt", ISSUER, audience, caller, lifetime)

    private fun sign(key: ECKey, type: String, issuer: String, audience: String, subject: String, lifetime: Long): String {
        val now = Instant.now()
        val claims = JWTClaimsSet.Builder().issuer(issuer).audience(audience).subject(subject)
            .issueTime(Date.from(now.minusSeconds(1))).expirationTime(Date.from(now.plusSeconds(lifetime)))
            .jwtID(id().toString()).claim("sid", id().toString()).build()
        return SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType(type)).keyID(key.keyID).build(), claims)
            .apply { sign(ECDSASigner(key)) }.serialize()
    }

    companion object {
        private const val UPLOADS = "/v1/media/uploads"
        private const val RESOLVE = "/internal/v1/media/resolve"
        private const val ISSUER = "https://workloads.example.test"
        private val TIMEOUT = Duration.ofSeconds(15)
        private val http = HttpClient.newHttpClient()
        private val identity = signingKey("media-test")
        private val workloadKey = signingKey("media-test-workload")
        private val stack by lazy { MediaTestStack.start() }
        private val s3 by lazy { S3TestServer() }

        private fun signingKey(kid: String) = ECKeyGenerator(Curve.P_256)
            .keyID(kid).keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.ES256).generate()

        private fun jwks(key: ECKey) = Files.createTempFile("media-test-jwks", ".json").also {
            Files.writeString(it, JWKSet(key.toPublicJWK()).toString())
            it.toFile().deleteOnExit()
        }.toString()

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            val keys = jwks(identity)
            val workloadKeys = jwks(workloadKey)
            registry.add("spring.datasource.url") { stack.url }
            registry.add("spring.datasource.username") { "media_app" }
            registry.add("spring.datasource.password") { "media-test-app" }
            registry.add("cookie.media.nats-url") { stack.natsUrl }
            registry.add("cookie.media.jwks-path") { keys }
            registry.add("cookie.media.workload-issuer") { ISSUER }
            registry.add("cookie.media.workload-jwks-path") { workloadKeys }
            registry.add("media.s3.endpoint") { s3.endpoint.toString() }
            registry.add("media.s3.region") { "us-east-1" }
            registry.add("media.s3.bucket") { s3.bucket }
            registry.add("media.s3.access-key") { s3.access }
            registry.add("media.s3.secret-key") { s3.secret }
        }

        @AfterAll
        @JvmStatic
        fun shutdown() {
            http.close()
            s3.close()
        }
    }
}

class PhotoTransfersTest {
    @Test
    fun `storage downloads reject redirects and excessive lengths without revealing signed URLs`() = runBlocking<Unit> {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val followed = AtomicBoolean()
        val credentials = AtomicBoolean()
        server.createContext("/redirect") { exchange ->
            credentials.set(exchange.requestHeaders.containsKey("Authorization"))
            exchange.responseHeaders.add("Location", "/target")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.createContext("/target") { exchange ->
            followed.set(true)
            exchange.sendResponseHeaders(404, -1)
            exchange.close()
        }
        server.createContext("/pending") { /* Leave the response pending until caller cancellation. */ }
        server.createContext("/oversized") { exchange ->
            exchange.responseHeaders.add("Content-Type", "image/jpeg")
            exchange.sendResponseHeaders(200, 2_097_153)
            exchange.close()
        }
        server.start()
        try {
            val origin = "http://127.0.0.1:${server.address.port}"
            PhotoTransfers(origin, allowLoopbackHttp = true).use { transfers ->
                val cancelled = withTimeoutOrNull(200) { transfers.download("$origin/pending") }
                assertEquals(null, cancelled)
                for ((path, status) in mapOf("/redirect" to 302, "/oversized" to null, "@127.0.0.1/target" to null)) {
                    val error = runCatching { transfers.download("$origin$path?secret=value") }.exceptionOrNull()
                    assertTrue(error is PhotoTransferException)
                    assertEquals(status, (error as PhotoTransferException).httpStatus)
                    assertFalse(error.stackTraceToString().contains("secret=value"))
                }
            }
            assertFalse(followed.get())
            assertFalse(credentials.get())
        } finally {
            server.stop(0)
        }
    }
}
