package com.cookie.media

import com.cookie.media.generated.model.MediaError
import com.cookie.media.generated.model.MediaErrorDetails
import com.cookie.platform.web.RequestIdFilter
import jakarta.servlet.http.HttpServletRequest
import org.springframework.dao.DataAccessException
import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.transaction.TransactionException
import org.springframework.web.ErrorResponse
import org.springframework.web.bind.MissingRequestHeaderException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException
import software.amazon.awssdk.core.exception.SdkException
import java.util.UUID

// RequestIdFilter runs before the body limit filter and MVC, including for invalid credentials.
internal fun mediaError(request: HttpServletRequest, code: String, details: MediaErrorDetails? = null) =
    MediaError(code, UUID.fromString(request.getAttribute(RequestIdFilter.REQUEST_ID_ATTRIBUTE) as String), details)

@RestControllerAdvice
internal class MediaErrorHandler {
    @ExceptionHandler(MediaFailure::class)
    fun failure(error: MediaFailure, request: HttpServletRequest): ResponseEntity<MediaError> =
        ResponseEntity.status(error.status)
            .contentType(MediaType.APPLICATION_JSON)
            .apply {
                if (error.status == 401) header("WWW-Authenticate", "Bearer")
                error.retryAfterSeconds?.let { header("Retry-After", it.toString()) }
            }
            .body(mediaError(request, error.code, error.details))

    @ExceptionHandler(MissingRequestHeaderException::class, MethodArgumentTypeMismatchException::class, HttpMessageNotReadableException::class)
    fun invalid(request: HttpServletRequest) = failure(MediaFailure(400, "INVALID_INPUT"), request)

    @ExceptionHandler(DataAccessException::class, TransactionException::class, SdkException::class)
    fun unavailable(request: HttpServletRequest) = failure(MediaFailure(503, "TEMPORARILY_UNAVAILABLE"), request)

    @ExceptionHandler(Exception::class)
    fun unexpected(error: Exception, request: HttpServletRequest): ResponseEntity<MediaError> {
        if (error is ErrorResponse && error.statusCode.is4xxClientError) {
            return ResponseEntity.status(error.statusCode)
                .headers(error.headers)
                .contentType(MediaType.APPLICATION_JSON)
                .body(mediaError(request, "HTTP_ERROR"))
        }
        // SDK and parser exception messages may contain credentials, input or signed URLs.
        LoggerFactory.getLogger(javaClass).error("Media request failed, errorType={}", error.javaClass.simpleName)
        return failure(MediaFailure(500, "INTERNAL_ERROR"), request)
    }
}
