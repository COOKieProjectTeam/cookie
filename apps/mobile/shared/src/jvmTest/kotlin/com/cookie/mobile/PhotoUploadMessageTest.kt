package com.cookie.mobile

import com.cookie.mobile.generated.api.MediaApi
import com.cookie.mobile.generated.model.MediaError
import com.cookie.mobile.generated.model.MediaErrorDetails
import com.cookie.mobile.generated.model.MediaUploadRequest
import com.sun.net.httpserver.HttpServer
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class PhotoUploadMessageTest {
    private val id = "550e8400-e29b-41d4-a716-446655440000"

    @Test fun clientSelectsCopyFromKnownReasonsAndHidesUnknownValues() {
        val quota = MediaError(code = "MEDIA_QUOTA_EXCEEDED", requestId = id)
        val reasons = listOf("UPLOAD_RATE", "DAILY_UPLOAD_COUNT", "DAILY_UPLOAD_BYTES", "ACTIVE_UPLOADS", "STORAGE_LIMIT")
        val messages = reasons.map { reason ->
            quota.copy(details = MediaErrorDetails(reason = reason, limit = 30L)).photoUploadMessage(429)
        }
        assertEquals(5, messages.distinct().size)
        assertEquals(MediaProblem.CAPACITY, quota.copy(code = "MEDIA_CAPACITY_EXCEEDED").problem(429))
        assertEquals(MediaProblem.VERIFICATION_LIMIT, quota.copy(code = "VERIFICATION_LIMIT_EXCEEDED").problem(429))
        val unknown = quota.copy(details = MediaErrorDetails(reason = "UNEXPECTED", limit = 1L))
        assertEquals("Не удалось сохранить фото. Достигнут лимит загрузок.", unknown.photoUploadMessage(429))
        assertEquals("Не удалось сохранить фото.", unknown.copy(code = "UNEXPECTED").photoUploadMessage(429))
    }

    @Test fun distinguishesUnverifiedUploadsFromReservationConflicts() = withResponses(
        Triple(409, "", errorJson("UPLOAD_NOT_VERIFIED")),
        Triple(409, "", errorJson("UPLOAD_CONFLICT")),
    ) { api ->
        val unverified = assertFailsWith<MediaRequestException> { mediaCall { api.completeMediaUpload(id) } }
        val conflict = assertFailsWith<MediaRequestException> { mediaCall { api.createMediaUpload(id, input) } }
        assertNotEquals(MediaProblem.OTHER, unverified.problem)
        assertNotEquals(MediaProblem.OTHER, conflict.problem)
        assertNotEquals(unverified.problem, conflict.problem)
        assertNotEquals(unverified.photoUploadMessage(), conflict.photoUploadMessage())
    }

    @Test fun rejectsCodesIncompatibleWithTheHttpStatus() = withResponses(
        Triple(413, "", errorJson("MEDIA_QUOTA_EXCEEDED")),
        Triple(429, "", errorJson("FILE_TOO_LARGE")),
        Triple(409, "", errorJson("MEDIA_CAPACITY_EXCEEDED")),
    ) { api ->
        repeat(3) {
            val failure = assertFailsWith<MediaRequestException> { mediaCall { api.createMediaUpload(id, input) } }
            assertEquals(MediaProblem.OTHER, failure.problem)
            assertEquals("Не удалось сохранить фото.", failure.photoUploadMessage())
        }
    }

    @Test fun readsGeneratedResponsesAndRetryHintsWithoutRepeatingRequests() = withResponses(
        Triple(429, "3600", """{"code":"MEDIA_QUOTA_EXCEEDED","requestId":"$id","details":{"reason":"DAILY_UPLOAD_COUNT","limit":30}}"""),
        Triple(429, "-1", "{invalid:secret"),
        Triple(503, "60", ""),
        Triple(500, "60", "<html>secret</html>"),
        Triple(204, "", ""),
    ) { api ->
        suspend fun denied() = assertFailsWith<MediaRequestException> {
            mediaCall { api.createMediaUpload(id, input) }
        }
        val quota = denied()
        assertEquals(429, quota.httpStatus)
        assertEquals(id, quota.requestId)
        assertEquals(3600L, quota.retryAfterSeconds)
        assertEquals(MediaProblem.DAILY_UPLOAD_COUNT, quota.problem)
        val broken = denied()
        assertNull(broken.retryAfterSeconds)
        assertNull(broken.requestId)
        assertEquals(MediaProblem.OTHER, broken.problem)
        assertFalse(broken.toString().contains("secret"))
        val unavailable = denied()
        assertEquals(503, unavailable.httpStatus)
        assertEquals(id, unavailable.requestId)
        assertEquals(60L, unavailable.retryAfterSeconds)
        assertNull(denied().retryAfterSeconds)
        assertEquals(Unit, mediaCall { api.deleteMedia(id) })
    }

    private val input = MediaUploadRequest(
        MediaUploadRequest.ContentType.IMAGE_SLASH_PNG, MediaUploadRequest.Purpose.DISH_PHOTO, 1L,
    )

    private fun errorJson(code: String) = """{"code":"$code","requestId":"$id"}"""

    private fun withResponses(vararg responses: Triple<Int, String, String>, test: suspend (MediaApi) -> Unit) = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val calls = AtomicInteger()
        server.createContext("/v1/media/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            val (status, delay, body) = responses.getOrNull(calls.getAndIncrement()) ?: Triple(500, "", "")
            exchange.responseHeaders.set("Content-Type", "application/json")
            if (status == 503) exchange.responseHeaders.set("X-Request-Id", id)
            if (delay == "-1") exchange.responseHeaders.set("X-Request-Id", "untrusted")
            if (delay.isNotEmpty()) exchange.responseHeaders.set("Retry-After", delay)
            exchange.sendResponseHeaders(status, if (body.isEmpty()) -1L else body.length.toLong())
            exchange.responseBody.use { if (body.isNotEmpty()) it.write(body.toByteArray()) }
        }
        server.start()
        val engine = CIO.create()
        try {
            val api = MediaApi(baseUrl = "http://127.0.0.1:${server.address.port}/v1", httpClientEngine = engine)
            api.setBearerToken("test-token")
            test(api)
            assertEquals(responses.size, calls.get())
        } finally {
            engine.close()
            server.stop(0)
        }
    }

    @Test fun networkFailuresAreSanitizedAndCancellationPropagates() = runBlocking {
        val network = assertFailsWith<MediaRequestException> { mediaCall<Unit> { throw IOException("secret") } }
        assertEquals(MediaProblem.NETWORK, network.problem)
        assertNull(network.httpStatus)
        assertNull(network.cause)
        assertFalse(network.toString().contains("secret"))
        val cancelled = CancellationException("cancelled")
        assertSame(cancelled, assertFailsWith<CancellationException> { mediaCall<Unit> { throw cancelled } })
    }
}
