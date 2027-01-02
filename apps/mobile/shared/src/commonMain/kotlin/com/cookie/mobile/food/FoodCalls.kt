package com.cookie.mobile.food

import com.cookie.mobile.generated.api.FoodApi
import com.cookie.mobile.generated.infrastructure.HttpResponse
import com.cookie.mobile.generated.model.CatalogError
import com.cookie.mobile.generated.model.CatalogProduct
import com.cookie.mobile.generated.model.CatalogSearchPage
import com.cookie.mobile.generated.model.Error as DiaryError
import io.ktor.client.call.body
import io.ktor.client.plugins.ResponseException
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

enum class FoodProblem(val text: String) {
    INVALID("Проверьте запрос."),
    SESSION("Войдите в аккаунт снова."),
    FORBIDDEN("Доступ к каталогу закрыт."),
    MISSING("Продукт не найден."),
    INCOMPLETE("В карточке недостаточно данных о питании."),
    EXPIRED("Обновите результаты поиска."),
    LIMITED("Слишком много запросов. Попробуйте позже."),
    UNAVAILABLE("Каталог временно недоступен."),
    FOOD_IN_FUTURE("Выберите текущее или прошедшее время."),
    DIARY_CLOSED("День закрыт для правок. Обновите дневник, чтобы увидеть доступные даты."),
    DIARY_TIME("Время приёма относится к другому дню дневника. Проверьте дату и время."),
    CALENDAR_UNAVAILABLE("Дневник доступен только для просмотра. Обновите его, чтобы проверить доступные даты."),
    PLAN_CONFLICT("Обновите меню и проверьте блюдо и количество перед повтором."),
    RECIPE_CONFLICT("Обновите рецепт и проверьте количество перед повтором."),
    SAVED_CONFLICT("Обновите список сохранённых блюд и проверьте состав перед повтором."),
    CONFLICT("Приём пищи изменился. Обновите дневник перед повтором."),
    OTHER("Не удалось выполнить запрос. Попробуйте снова."),
}

class CatalogRequestFailure(
    val status: Int?, val problem: FoodProblem, val retryAfterSeconds: Long? = null, val requestId: String? = null,
) : Exception(problem.text)

private fun problem(status: Int, code: String?) = when (status to code) {
    400 to "INVALID_INPUT" -> FoodProblem.INVALID
    400 to "INVALID_CURSOR", 410 to "SEARCH_SNAPSHOT_EXPIRED" -> FoodProblem.EXPIRED
    401 to "INVALID_ACCESS_TOKEN" -> FoodProblem.SESSION
    403 to "ACCOUNT_DELETED" -> FoodProblem.FORBIDDEN
    404 to "FOOD_NOT_FOUND" -> FoodProblem.MISSING
    422 to "FOOD_NOT_USABLE" -> FoodProblem.INCOMPLETE
    429 to "RATE_LIMITED" -> FoodProblem.LIMITED
    503 to "SOURCE_UNAVAILABLE", 503 to "AUTHENTICATION_UNAVAILABLE" -> FoodProblem.UNAVAILABLE
    else -> FoodProblem.OTHER
}

private suspend inline fun <reified T : Any> io.ktor.client.statement.HttpResponse.errorOrNull(): T? =
    try { body<T>() }
    catch (e: CancellationException) { throw e }
    catch (_: Exception) { currentCoroutineContext().ensureActive(); null }

private suspend fun failure(response: io.ktor.client.statement.HttpResponse): CatalogRequestFailure {
    val status = response.status.value
    val error = response.errorOrNull<CatalogError>()
    val delay = if (status == 429 || status == 503) {
        response.headers.getAll(HttpHeaders.RetryAfter)?.singleOrNull()
            ?.takeIf { value -> value.all { it in '0'..'9' } }?.toLongOrNull()?.takeIf { it > 0 }
    } else null
    return CatalogRequestFailure(status, problem(status, error?.code), delay, error?.requestId)
}

internal suspend fun <T : Any> catalogCall(request: suspend () -> HttpResponse<T>): T {
    currentCoroutineContext().ensureActive()
    var status: Int? = null
    try {
        val result = request()
        status = result.status
        if (!result.success) throw failure(result.response)
        return result.body()
    } catch (e: CancellationException) { throw e }
    catch (e: CatalogRequestFailure) { throw e }
    catch (e: ResponseException) { throw failure(e.response) }
    catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        throw CatalogRequestFailure(status, FoodProblem.OTHER)
    }
}

suspend fun FoodApi.search(query: String, cursor: String? = null): CatalogSearchPage =
    catalogCall { searchFoods(query, cursor) }

suspend fun FoodApi.card(barcode: String): CatalogProduct = catalogCall { getFoodByBarcode(barcode) }

class FoodConfirmationFailure(val status: Int, val problem: FoodProblem) : Exception(problem.text)

internal suspend fun <T : Any> HttpResponse<T>.checkedConfirmation(conflictProblem: FoodProblem = FoodProblem.CONFLICT): HttpResponse<T> {
    if (success) return this
    val problem = when (status to response.errorOrNull<DiaryError>()?.code) {
        409 to "VERSION_OR_IDEMPOTENCY_CONFLICT" -> conflictProblem
        409 to "DIARY_DAY_CLOSED", 409 to "DIARY_WINDOW_CHANGED" -> FoodProblem.DIARY_CLOSED
        400 to "FOOD_IN_FUTURE" -> FoodProblem.FOOD_IN_FUTURE
        400 to "DIARY_DATE_MISMATCH" -> FoodProblem.DIARY_TIME
        503 to "DIARY_CALENDAR_UNAVAILABLE" -> FoodProblem.CALENDAR_UNAVAILABLE
        else -> FoodProblem.OTHER
    }
    throw FoodConfirmationFailure(status, problem)
}
