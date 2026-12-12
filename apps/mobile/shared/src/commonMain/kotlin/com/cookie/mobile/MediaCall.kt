package com.cookie.mobile

import com.cookie.mobile.generated.infrastructure.HttpResponse
import com.cookie.mobile.generated.model.MediaError
import io.ktor.client.call.body
import io.ktor.client.plugins.ResponseException
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.IOException
import kotlin.uuid.Uuid

enum class MediaProblem {
    DAILY_UPLOAD_COUNT, DAILY_UPLOAD_BYTES, UPLOAD_RATE, ACTIVE_UPLOADS, STORAGE_LIMIT,
    QUOTA, CAPACITY, VERIFICATION_LIMIT, FILE_TOO_LARGE, UPLOAD_NOT_VERIFIED, UPLOAD_CONFLICT, NETWORK, OTHER,
}

internal fun MediaError.problem(status: Int): MediaProblem = when (status to code) {
    409 to "UPLOAD_NOT_VERIFIED" -> MediaProblem.UPLOAD_NOT_VERIFIED
    409 to "UPLOAD_CONFLICT" -> MediaProblem.UPLOAD_CONFLICT
    429 to "MEDIA_QUOTA_EXCEEDED" -> when (details?.reason) {
        "DAILY_UPLOAD_COUNT" -> MediaProblem.DAILY_UPLOAD_COUNT
        "DAILY_UPLOAD_BYTES" -> MediaProblem.DAILY_UPLOAD_BYTES
        "UPLOAD_RATE" -> MediaProblem.UPLOAD_RATE
        "ACTIVE_UPLOADS" -> MediaProblem.ACTIVE_UPLOADS
        "STORAGE_LIMIT" -> MediaProblem.STORAGE_LIMIT
        else -> MediaProblem.QUOTA
    }
    429 to "MEDIA_CAPACITY_EXCEEDED" -> MediaProblem.CAPACITY
    429 to "VERIFICATION_LIMIT_EXCEEDED" -> MediaProblem.VERIFICATION_LIMIT
    413 to "FILE_TOO_LARGE" -> MediaProblem.FILE_TOO_LARGE
    else -> MediaProblem.OTHER
}

class MediaRequestException internal constructor(
    val problem: MediaProblem,
    val httpStatus: Int? = null,
    val retryAfterSeconds: Long? = null,
    val requestId: String? = null,
) : Exception("Media request failed") {
    fun photoUploadMessage(): String = problem.photoUploadMessage()
}

/** Execute one generated Media API operation. Retry-After is a hint, never a request to repeat a write. */
suspend fun <T : Any> mediaCall(request: suspend () -> HttpResponse<T>): T {
    currentCoroutineContext().ensureActive()
    var status: Int? = null
    try {
        val result = request()
        status = result.status
        if (!result.success) throw mediaFailure(result.response)
        return result.body()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: MediaRequestException) {
        throw failure
    } catch (failure: ResponseException) {
        // Ktor clients configured with expectSuccess throw before the generated wrapper is built.
        throw mediaFailure(failure.response)
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        val problem = if (failure is IOException) MediaProblem.NETWORK else MediaProblem.OTHER
        throw MediaRequestException(problem, status)
    }
}

private suspend fun mediaFailure(response: io.ktor.client.statement.HttpResponse): MediaRequestException {
    currentCoroutineContext().ensureActive()
    val status = response.status.value
    val delay = if (status == 429 || status == 503) {
        response.headers.getAll(HttpHeaders.RetryAfter)?.singleOrNull()
            ?.takeIf { value -> value.all { it in '0'..'9' } }?.toLongOrNull()?.takeIf { it > 0 }
    } else null
    val error = if (status in 400..499) {
        try {
            response.body<MediaError>()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null
        }
    } else null
    val ids = response.headers.getAll("X-Request-Id")
    val requestId = (if (ids == null) error?.requestId else ids.singleOrNull())
        ?.let { Uuid.parseHexDashOrNull(it)?.toString() }
    return MediaRequestException(error?.problem(status) ?: MediaProblem.OTHER, status, delay, requestId)
}
