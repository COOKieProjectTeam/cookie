package com.cookie.mobile.food

import com.cookie.mobile.generated.model.AddRecipeToDiaryInput
import com.cookie.mobile.generated.model.DiaryRecipeSource
import com.cookie.mobile.generated.model.DiaryRecipePreviewInput
import com.cookie.mobile.generated.model.DiaryRecipePreview
import com.cookie.mobile.generated.model.DiaryPortion
import com.cookie.mobile.generated.model.DiaryPlanItemQuery
import com.cookie.mobile.generated.model.DiaryRecipeAmountPatch
import com.cookie.mobile.generated.model.RecipeDiaryFact
import com.cookie.mobile.generated.model.SavedDishPreviewInput
import com.cookie.mobile.generated.model.MealPatch
import com.cookie.mobile.generated.model.Meal
import com.cookie.mobile.generated.model.AddDishToMealInput
import com.cookie.mobile.generated.model.FoodEntryInput
import kotlin.uuid.Uuid
import com.cookie.mobile.generated.model.DishInput
import com.cookie.mobile.generated.model.MealInput
import com.cookie.mobile.generated.model.ConsumeSavedDishInput
import com.cookie.mobile.generated.model.SavedDish
import com.cookie.mobile.generated.model.SavedDishInput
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

/** Keep the destination and request together across retries, even when the screen reloads. */
@kotlinx.serialization.Serializable
class AddEntry private constructor(val dishId: String, val input: FoodEntryInput, val key: String) {
    constructor(dishId: String, input: FoodEntryInput) : this(dishId, input, newKey())
}

@kotlinx.serialization.Serializable
class SaveDish private constructor(val input: SavedDishInput, val key: String) {
    constructor(input: SavedDishInput) : this(input.copy(items = input.items.toList()), newKey())
}

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
private fun newKey() = Uuid.random().toString()

@kotlinx.serialization.Serializable
class ConsumeDish private constructor(val savedDishId: String, val input: ConsumeSavedDishInput) {
    constructor(shown: SavedDish, date: LocalDate, time: Instant, timezone: String, multiplier: String? = null) : this(
        shown.id, ConsumeSavedDishInput(newKey(), date, time, timezone, expectedSavedDishVersion = shown.version, multiplier = multiplier)
    )
}

/** Freeze the displayed calculation and intention. A second helping is a new command. */
@kotlinx.serialization.Serializable
class EatRecipe private constructor(val input: AddRecipeToDiaryInput) {
    constructor(source: DiaryRecipeSource, shown: DiaryRecipePreview, date: LocalDate, time: Instant, timezone: String) :
        this(AddRecipeToDiaryInput(source.copy(selection = source.selection?.let { selection ->
            selection.copy(excludedLineIds = selection.excludedLineIds.toList(),
                choiceSelections = selection.choiceSelections.map { it.copy(lineIds = it.lineIds.toList()) },
                quantitySteps = selection.quantitySteps.toList())
        }), shown.consumedAmount, shown.previewDigest, newKey(), time, date, timezone))
}

/** Pass the same immutable selection on retry. Never regenerate the UUID in the HTTP layer. */
class FoodCommands(baseUrl: String, engine: HttpClientEngine, token: String) {
    private val diary = DiaryApi(baseUrl=baseUrl, httpClientEngine=engine, jsonSerializer=foodCommandJson)
        .apply { setBearerToken(token) }
    suspend fun day(date: LocalDate): DiaryScreen {
        val started = kotlin.time.TimeSource.Monotonic.markNow()
        return DiaryScreen(diary.getDiaryDay(date).checkedConfirmation().body(), started)
    }

    private fun conflict(source: DiaryRecipeSource) = when {
        source.planItemId != null -> FoodProblem.PLAN_CONFLICT
        source.historyDishId != null -> FoodProblem.CONFLICT
        else -> FoodProblem.RECIPE_CONFLICT
    }
    suspend fun preview(source: DiaryRecipeSource, amount: DiaryPortion? = null) =
        diary.previewDiaryRecipe(DiaryRecipePreviewInput(source, amount)).checkedConfirmation(conflict(source))
    suspend fun preview(shown: SavedDish, multiplier: String? = null) =
        diary.previewSavedDish(shown.id, SavedDishPreviewInput(shown.version, multiplier))
            .checkedConfirmation(FoodProblem.SAVED_CONFLICT)
    suspend fun eat(command: EatRecipe) = diary.addRecipeToDiary(command.input).checkedConfirmation(conflict(command.input.source))
    suspend fun correct(shown: RecipeDiaryFact, amount: DiaryPortion) =
        diary.updateDiaryRecipeAmount(shown.dishId, DiaryRecipeAmountPatch(shown.version, amount)).checkedConfirmation()
    suspend fun move(shown: Meal, date: LocalDate, time: Instant) =
        diary.updateMeal(shown.id, MealPatch(version=shown.version, eatenAt=time, localDate=date)).checkedConfirmation()
    suspend fun remove(shown: RecipeDiaryFact) = diary.deleteDish(shown.dishId, shown.version).checkedConfirmation()
    suspend fun facts(items: Set<String>) = diary.listDiaryPlanItemFacts(DiaryPlanItemQuery(items)).checkedConfirmation()
    suspend fun addEntry(command: AddEntry) =
        diary.addFoodEntry(command.dishId, command.input, command.key).checkedConfirmation()
    suspend fun save(command: SaveDish) =
        diary.createSavedDish(command.input, command.key).checkedConfirmation(FoodProblem.SAVED_CONFLICT)
    suspend fun consume(command: ConsumeDish) =
        diary.consumeSavedDish(command.savedDishId, command.input).checkedConfirmation(FoodProblem.SAVED_CONFLICT)
    suspend fun add(mealId: String, command: AddDishToMealInput) = diary.addDishToMeal(mealId,command).checkedConfirmation()
    suspend fun create(command: MealInput) = diary.createMeal(command).checkedConfirmation()
}
