package com.cookie.mobile.food

import com.cookie.mobile.generated.model.AddDishToMealInput
import com.cookie.mobile.generated.model.FoodEntryInput
import kotlin.uuid.Uuid
import com.cookie.mobile.generated.model.DishInput
import com.cookie.mobile.generated.model.MealInput
import com.cookie.mobile.generated.api.DiaryApi
import kotlinx.datetime.LocalDate
import kotlin.time.Instant
import io.ktor.client.engine.HttpClientEngine

/** Retain the returned command (including its UUID) until the outcome is known. */
@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
fun confirmFoods(
    items: List<FoodEntryInput>,
    existingGroups: Int,
    name: String? = null,
    mediaIds: List<String>? = null,
): AddDishToMealInput {
    require(items.size in 1..100 && existingGroups in 0..49)
    require(name == null || name.isNotBlank() && name.length <= 200)
    val command = AddDishToMealInput(Uuid.random().toString(), items.toList(), name, photoIds(mediaIds))
    require(foodCommandJson.encodeToString(command).encodeToByteArray().size <= 262144)
    return command
}

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
fun confirmMeal(dishes: List<DishInput>, date: LocalDate, time: Instant, timezone: String): MealInput {
    require(dishes.size in 1..50 && dishes.all { it.items.size in 1..100 })
    val selection = dishes.map { it.copy(items = it.items.toList(), mediaIds = photoIds(it.mediaIds)) }
    val command = MealInput(Uuid.random().toString(), date, time, selection, timezone)
    require(foodCommandJson.encodeToString(command).encodeToByteArray().size <= 262144)
    return command
}

// Normalize before freezing the request. Order is part of the idempotency hash.
@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
private fun photoIds(ids: List<String>?): List<String>? {
    if (ids == null) return null
    require(ids.size <= 5)
    val canonical = ids.map { Uuid.parse(it).toString() }
    require(canonical.distinct().size == canonical.size)
    return canonical
}

/** Pass the same immutable selection on retry. Never regenerate the UUID in the HTTP layer. */
class FoodCommands(baseUrl: String, engine: HttpClientEngine, token: String) {
    private val diary = DiaryApi(baseUrl=baseUrl, httpClientEngine=engine, jsonSerializer=foodCommandJson)
        .apply { setBearerToken(token) }
    suspend fun add(mealId: String, command: AddDishToMealInput) = diary.addDishToMeal(mealId,command).checkedConfirmation()
    suspend fun create(command: MealInput) = diary.createMeal(command).checkedConfirmation()
}
