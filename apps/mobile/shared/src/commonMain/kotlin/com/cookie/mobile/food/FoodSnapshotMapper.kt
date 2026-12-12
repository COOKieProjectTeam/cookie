package com.cookie.mobile.food

import com.cookie.mobile.generated.api.FoodApi
import com.cookie.mobile.generated.model.*
import kotlinx.serialization.json.Json

/** Use only for create commands. PATCH has distinct explicit-null semantics. */
val foodCommandJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = false
}

// Compare exact millionths, including JSON in exponential notation on the wire.
private fun String.micros(): Long {
    val parts = lowercase().split('e')
    require(parts.size <= 2 && parts.first().matches(Regex("[0-9]+([.][0-9]+)?")))
    val exponent = parts.getOrNull(1)?.toInt() ?: 0
    require(exponent in -20..20)
    val mantissa = parts.first()
    val digits = mantissa.replace(".", "")
    val shift = 6 + exponent - mantissa.substringAfter('.', "").length
    val scaled = if (shift >= 0) digits + "0".repeat(shift) else {
        require(digits.takeLast(-shift).all { it == '0' })
        digits.dropLast(-shift).ifEmpty { "0" }
    }
    return scaled.toLong().also { require(it in 0..1_000_000_000_000L) }
}

private fun String.transport(positive: Boolean = false): Double {
    val expected = micros()
    require(!positive || expected > 0)
    val number = toDouble()
    require(number.isFinite() && foodCommandJson.encodeToString(number).micros() == expected)
    return number
}

enum class FoodIllustration { YOGURT, MILK, DAIRY, FRUIT, DRINK, GENERIC }

fun foodIllustration(category: String?) =
    FoodIllustration.entries.firstOrNull { it.name == category } ?: FoodIllustration.GENERIC

private fun barcodeKey(raw: String): String {
    require(raw.matches(Regex("[0-9]{1,32}")))
    val digits = raw.trimStart('0')
    return digits.padStart(if (digits.length <= 8) 8 else 13, '0')
}

fun CatalogProduct.toFoodEntry(quantity: String? = null, measure: CatalogMeasure? = null): FoodEntryInput {
    val selected = quantity ?: if (measure == null) displayQuantity.value else "1"
    require(name.isNotBlank() && name.length <= 200 && brand?.let { it.isBlank() || it.length > 200 } != true)
    require(source.barcode.matches(Regex("[0-9]{1,32}")))
    val serving = measure?.let {
        require(it in measures && it.name.isNotBlank() && it.name.length <= 200)
        val mass = it.baseAmount.transport(true)
        require(selected.micros() <= 1_000_000_000_000_000_000L / it.baseAmount.micros())
        Serving(it.name, mass)
    }
    val unit = if (serving == null) Amount.Unit.valueOf(baseUnit.value) else Amount.Unit.PIECE
    val n = nutritionPer100
    val total = n.totalCarbohydrateG
    require(n.carbsG == null || total == null)
    if (total != null) require((n.fiberG?.micros() ?: 0) <= total.micros())
    return FoodEntryInput(
        source = FoodRef(FoodRef.Type.OPEN_FOOD_FACTS, barcode = source.barcode),
        name = name, brand = brand, category = category.takeIf {
            it.matches(Regex("[A-Z][A-Z0-9_]{0,47}"))
        } ?: "GENERIC", baseUnit = FoodEntryInput.BaseUnit.valueOf(baseUnit.value),
        amount = Amount(selected.transport(true), unit), serving = serving,
        nutritionPer100 = NutritionInput(n.calories.transport(), n.proteinG?.transport(), n.fatG?.transport(),
            total?.transport(), n.carbsG?.transport(), n.fiberG?.transport()),
    )
}

/** A missing or ambiguous measure resets to the new product's 100 g/ml presentation. */
fun CatalogProduct.reselect(previous: RecentFoodsResponseItemsInner): FoodEntryInput {
    require(previous.source.type == FoodRef.Type.OPEN_FOOD_FACTS && barcodeKey(source.barcode) == barcodeKey(requireNotNull(previous.source.barcode)))
    if (previous.baseUnit.value != baseUnit.value) return toFoodEntry("100")
    val quantity = previous.previousAmount.value.toString()
    if (previous.previousAmount.unit.value == baseUnit.value) return toFoodEntry(quantity)
    val measure = measures.singleOrNull { it.name == previous.serving?.name } ?: return toFoodEntry("100")
    val mass = measure.baseAmount.micros()
    if (mass == 0L || quantity.micros() > 1_000_000_000_000_000_000L / mass) return toFoodEntry("100")
    return toFoodEntry(quantity, measure)
}

suspend fun FoodApi.refreshSelection(previous: RecentFoodsResponseItemsInner): FoodEntryInput {
    require(previous.source.type == FoodRef.Type.OPEN_FOOD_FACTS)
    return card(requireNotNull(previous.source.barcode)).reselect(previous)
}
