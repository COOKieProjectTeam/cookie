package com.cookie.mobile

import com.cookie.mobile.food.AddEntry
import com.cookie.mobile.food.SaveDish
import com.cookie.mobile.food.foodCommandJson
import com.cookie.mobile.generated.model.Amount
import com.cookie.mobile.generated.model.FoodEntryInput
import com.cookie.mobile.generated.model.FoodRef
import com.cookie.mobile.generated.model.NutritionInput
import com.cookie.mobile.generated.model.SavedDishInput
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class DiaryIntentTest {
    @Test fun savingFreezesSelectionAndPreservesKeyAcrossRestarts() {
        val item = FoodEntryInput(FoodRef(FoodRef.Type.MANUAL), "Йогурт", FoodEntryInput.BaseUnit.G,
            Amount(100.0, Amount.Unit.G), NutritionInput(64.0))
        val selected = mutableListOf(item)
        val input = SavedDishInput("Завтрак", selected)
        val save = SaveDish(input)
        val request = foodCommandJson.encodeToString(save)
        assertNotEquals(save.key, SaveDish(input).key)
        selected.clear()
        assertEquals(request, foodCommandJson.encodeToString(save))
        assertEquals(save.key, foodCommandJson.decodeFromString<SaveDish>(request).key)

        val add = AddEntry("8c9ee990-6716-4dd2-a3fb-ef4edb9f1e2d", item)
        assertNotEquals(add.key, AddEntry(add.dishId, item).key)
        assertEquals(add.key, foodCommandJson.decodeFromString<AddEntry>(foodCommandJson.encodeToString(add)).key)
    }
}
