package com.cookie.mobile

import com.cookie.mobile.generated.infrastructure.HttpResponse
import com.cookie.mobile.generated.model.RecipeError
import io.ktor.client.call.body
import io.ktor.client.plugins.ResponseException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.uuid.Uuid

enum class CookingAction { RESUME, CANCEL }

/** Only ABORTED permits a new planned start with a fresh key after explicit user action. */
enum class PlannedStartState { UNKNOWN, NOT_STARTED, PENDING, ABORTED }

// Unknown or contradictory errors must not authorize switching keys.
private fun isPlannedStartRejection(status: Int?, code: String?) = when (code) {
    "PLANNER_UNAVAILABLE", "RECONCILIATION_REQUIRED" -> status == 503
    "UNSUPPORTED_SNAPSHOT" -> status == 500
    "PLANNED_COOK_UNAVAILABLE" -> status == 403 || status == 404 || status == 409
    "PRO_REQUIRED", "PLANNING_DENIED", "RECIPE_LOCKED", "CUSTOMIZATION_LOCKED" -> status == 403
    "NOT_FOUND" -> status == 404
    "INVALID_SELECTION" -> status == 400 || status == 409
    "INVALID_SERVINGS" -> status == 400
    "START_INTERRUPTED", "ACTIVE_SESSION_EXISTS", "PLANNED_COOK_USED", "PLANNED_SELECTION_MISMATCH",
    "PLANNING_UNAVAILABLE", "RECIPE_REVOKED", "RESTRICTIONS_CHANGED", "ATTEMPT_CONFLICT", "ATTEMPT_MISSING" -> status == 409
    else -> false
}

class RecipeRequestException internal constructor(
    val httpStatus: Int?,
    val requestId: String? = null,
    error: RecipeError? = null,
) : Exception("Recipe request failed") {
    val code = error?.code
    val plannedStartState = when (error?.details?.get("plannedStartState")) {
        "NOT_STARTED" if httpStatus == 503 && code == "PLANNER_UNAVAILABLE" -> PlannedStartState.NOT_STARTED
        "PENDING" if httpStatus == 409 && code == "START_PENDING" -> PlannedStartState.PENDING
        "ABORTED" if isPlannedStartRejection(httpStatus, code) -> PlannedStartState.ABORTED
        else -> PlannedStartState.UNKNOWN
    }
    val sessionId = if (httpStatus == 409 && code == "ACTIVE_SESSION_EXISTS") {
        error?.details?.get("sessionId")?.let { Uuid.parseHexDashOrNull(it)?.toString() }
    } else null
    val actions = if (sessionId != null) {
        val offered = error?.details?.get("actions").orEmpty().split(',')
        CookingAction.entries.filter { it.name in offered }.toSet()
    } else emptySet()
    val currentVersion = if (httpStatus == 409 && code == "RECIPE_VERSION_CONFLICT") {
        error?.details?.get("currentVersion")?.toLongOrNull()?.takeIf { it > 0 }
    } else null

    fun userMessage(): String = when {
        sessionId != null && actions.isNotEmpty() -> "Вы уже готовите это блюдо."
        plannedStartState == PlannedStartState.PENDING -> "Запуск готовки ещё не подтверждён."
        plannedStartState == PlannedStartState.NOT_STARTED -> "Сервис временно недоступен. Повторите запрос позже."
        plannedStartState == PlannedStartState.ABORTED -> "Не удалось начать готовку."
        currentVersion != null -> "Рецепт изменился. Откройте новую версию."
        httpStatus == 400 && code == "INVALID_SERVINGS" -> "Укажите целое число порций от 1 до 9999."
        httpStatus == 401 && code == "INVALID_ACCESS_TOKEN" -> "Войдите в аккаунт."
        httpStatus == 403 && (code == "RECIPE_LOCKED" || code == "CUSTOMIZATION_LOCKED") -> "Недостаточно прав."
        httpStatus == 404 && code == "NOT_FOUND" -> "Запись не найдена."
        httpStatus == 503 && code in setOf("UNAVAILABLE", "AUTHENTICATION_UNAVAILABLE", "RECONCILIATION_REQUIRED") -> "Сервис временно недоступен."
        else -> "Не удалось выполнить запрос."
    }
}

/** Execute a generated Recipe operation once. The caller chooses whether to resume or cancel. */
suspend fun <T : Any> recipeCall(request: suspend () -> HttpResponse<T>): T {
    currentCoroutineContext().ensureActive()
    var status: Int? = null
    try {
        val result = request()
        status = result.status
        if (!result.success) throw recipeFailure(result.response)
        return result.body()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: RecipeRequestException) {
        throw failure
    } catch (failure: ResponseException) {
        throw recipeFailure(failure.response)
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        throw RecipeRequestException(status)
    }
}

private suspend fun recipeFailure(response: io.ktor.client.statement.HttpResponse): RecipeRequestException {
    currentCoroutineContext().ensureActive()
    val error = try {
        response.body<RecipeError>()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }
    val id = response.headers.getAll("X-Request-Id")?.singleOrNull()
        ?.let { Uuid.parseHexDashOrNull(it)?.toString() }
    val valid = error?.takeIf { id != null && id.equals(it.requestId, ignoreCase = true) }
    return RecipeRequestException(response.status.value, id, valid)
}
