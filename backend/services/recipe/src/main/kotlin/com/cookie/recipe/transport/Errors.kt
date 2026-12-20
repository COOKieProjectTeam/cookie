package com.cookie.recipe.transport

import com.cookie.platform.web.RequestIdFilter
import com.cookie.recipe.RecipeFailure
import com.cookie.recipe.generated.model.RecipeError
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
    fun failure(exception: Exception, request: HttpServletRequest): ResponseEntity<RecipeError> {
        val error = when (exception) {
            is RecipeFailure -> exception
            is DataAccessException, is TransactionException -> RecipeFailure("UNAVAILABLE", 503)
            is HttpMessageNotReadableException -> {
                val path = generateSequence<Throwable>(exception) { it.cause }
                    .filterIsInstance<tools.jackson.databind.DatabindException>()
                    .flatMap { it.path.asSequence() }.map { it.propertyName }.toSet()
                RecipeFailure(if ("servings" in path) "INVALID_SERVINGS" else "INVALID_REQUEST")
            }
            is com.cookie.recipe.domain.ChoiceBudgetExceeded -> RecipeFailure("CHOICE_BUDGET_EXCEEDED")
            is MethodArgumentTypeMismatchException, is IllegalArgumentException -> RecipeFailure("INVALID_REQUEST")
            is ErrorResponse -> RecipeFailure("HTTP_ERROR", exception.statusCode.value())
            else -> RecipeFailure("INTERNAL_ERROR", 500)
        }
        val response = ResponseEntity.status(error.status)
        if (exception is ErrorResponse) response.headers(exception.headers)
        if (error.status == 401) {
            val challenge = if (error.code == "INVALID_OPERATOR") {
                "Basic realm=\"Recipe operator\", charset=\"UTF-8\""
            } else "Bearer"
            response.header(HttpHeaders.WWW_AUTHENTICATE, challenge)
        }
        error.retryAfterSeconds?.let { response.header(HttpHeaders.RETRY_AFTER, it.toString()) }
        return response.cacheControl(CacheControl.noStore()).body(recipeError(request, error))
    }
}

internal fun recipeError(request: HttpServletRequest, error: RecipeFailure): RecipeError {
    request.setAttribute("recipe.error", error.code)
    val requestId = request.getAttribute(RequestIdFilter.REQUEST_ID_ATTRIBUTE) as? String
    return RecipeError(error.code, requestId?.let(UUID::fromString) ?: UUID.randomUUID(), error.details.ifEmpty { null })
}
