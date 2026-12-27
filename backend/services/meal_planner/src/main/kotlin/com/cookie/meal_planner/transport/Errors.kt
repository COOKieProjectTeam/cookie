package com.cookie.meal_planner.transport

import com.cookie.platform.web.RequestIdFilter
import com.cookie.meal_planner.MealPlannerFailure
import com.cookie.meal_planner.generated.model.MealPlannerError
import jakarta.servlet.http.HttpServletRequest
import org.springframework.dao.DataAccessException
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.transaction.TransactionException
import org.springframework.web.ErrorResponse
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException
import java.util.UUID

@RestControllerAdvice
class Errors {
    @ExceptionHandler(Exception::class)
    fun failure(exception: Exception, request: HttpServletRequest): ResponseEntity<MealPlannerError> {
        val error = when (exception) {
            is MealPlannerFailure -> exception
            is DataAccessException, is TransactionException -> MealPlannerFailure("UNAVAILABLE", 503)
            is HttpMessageNotReadableException -> MealPlannerFailure("INVALID_REQUEST")
            is MethodArgumentTypeMismatchException, is IllegalArgumentException -> MealPlannerFailure("INVALID_REQUEST")
            is ErrorResponse -> MealPlannerFailure("HTTP_ERROR", exception.statusCode.value())
            else -> MealPlannerFailure("INTERNAL_ERROR", 500)
        }
        val response = ResponseEntity.status(error.status)
        if (exception is ErrorResponse) response.headers(exception.headers)
        if (error.status == 401) {
            response.header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
        }
        error.retryAfterSeconds?.let { response.header(HttpHeaders.RETRY_AFTER, it.toString()) }
        return response.cacheControl(CacheControl.noStore()).body(mealPlannerError(request, error))
    }
}

internal fun mealPlannerError(request: HttpServletRequest, error: MealPlannerFailure): MealPlannerError {
    request.setAttribute("meal_planner.error", error.code)
    val requestId = request.getAttribute(RequestIdFilter.REQUEST_ID_ATTRIBUTE) as? String
    return MealPlannerError(error.code, requestId?.let(UUID::fromString) ?: UUID.randomUUID(), error.details.ifEmpty { null })
}
