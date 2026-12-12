package com.cookie.recipe.transport

import com.cookie.recipe.RecipeFailure
import org.springframework.dao.DataAccessException
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.transaction.TransactionException
import org.springframework.web.ErrorResponse
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import java.util.UUID

@RestControllerAdvice
class Errors {
    @ExceptionHandler(Exception::class)
    fun failure(exception: Exception): ResponseEntity<Map<String, Any>> {
        val error = when (exception) {
            is RecipeFailure -> exception
            is DataAccessException, is TransactionException -> RecipeFailure("UNAVAILABLE", 503)
            is HttpMessageNotReadableException, is IllegalArgumentException -> RecipeFailure("INVALID_REQUEST")
            is ErrorResponse -> RecipeFailure("HTTP_ERROR", exception.statusCode.value())
            else -> RecipeFailure("INTERNAL_ERROR", 500)
        }
        val message = when (error.status) {
            401 -> "Требуется авторизация."
            403 -> "Недостаточно прав."
            404 -> "Запись не найдена."
            409, 412 -> "Данные изменились. Обновите страницу."
            503 -> "Сервис временно недоступен."
            else -> "Не удалось выполнить запрос."
        }
        return ResponseEntity.status(error.status).cacheControl(CacheControl.noStore()).body(
            mapOf("code" to error.code, "message" to message, "requestId" to UUID.randomUUID(), "details" to error.details))
    }
}
