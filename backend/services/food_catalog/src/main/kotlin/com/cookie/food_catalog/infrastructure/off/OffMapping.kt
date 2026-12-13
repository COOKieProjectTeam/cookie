package com.cookie.food_catalog.infrastructure.off

import com.cookie.food_catalog.domain.*
import tools.jackson.databind.JsonNode
import java.math.BigDecimal

internal fun JsonNode.textValue(key: String) = path(key).takeIf { it.isString }?.asString()?.trim()?.takeIf { it.isNotBlank() }
internal fun JsonNode.number(): BigDecimal? = when {
    isNumber -> decimalValue()
    isString && asString().length <= 32 -> asString().toBigDecimalOrNull()
    else -> null
}?.takeIf { it.scale() in -12..18 && it.precision() <= 32 }
internal fun String.base() = when (lowercase()) {
    "g", "г" -> Base.G
    "ml", "мл" -> Base.ML
    else -> null
}
internal fun JsonNode.portion(pack: Boolean, basis: Portion? = null): Portion? {
    val key = if (pack) "product_quantity" else "serving_quantity"
    val raw = textValue(if (pack) "quantity" else "serving_size")
    val match = raw?.let { Regex("""(?i)^\s*(\d+(?:[.,]\d+)?)\s*(ml|g|мл|г)\s*$""").matchEntire(it) }
    val size = match?.groupValues?.get(1)?.replace(',', '.')?.toBigDecimalOrNull()
    if (hasNonNull(key) && path(key).number() == null) return null
    val amount = path(key).number() ?: size ?: basis?.amount ?: return null
    if (textValue(key + "_unit")?.let { it.base() == null } == true) return null
    val unit = textValue(key + "_unit")?.base() ?: match?.groupValues?.get(2)?.base() ?: basis?.unit ?: return null
    if (basis != null && (basis.amount.compareTo(amount) != 0 || basis.unit != unit)) return null
    if (!amount.inRange() || amount.signum() == 0 || (size != null && (amount.compareTo(size) != 0 ||
            match.groupValues[2].base() != unit))) return null
    return Portion(if (pack) "Упаковка" else raw?.takeIf { it.length <= 200 } ?: "Порция", amount, unit)
}

internal fun normalize(values: JsonNode, suffix: String, basis: BigDecimal): Nutrients? {
    val result = mutableMapOf<String, BigDecimal>()
    for (key in listOf("energy-kcal", "energy-kj", "fat", "proteins", "carbohydrates", "carbohydrates-total", "fiber")) {
        val raw = values.path(key + suffix)
        if (raw.isMissingNode || raw.isNull) continue
        val unit = raw.textValue("unit")?.lowercase()
        if (unit != null && unit != when (key) { "energy-kcal" -> "kcal"; "energy-kj" -> "kj"; else -> "g" }) return null
        val amount = if (raw.isObject) raw.path("value") else raw
        // Product v3 may compute the other energy unit. Only declared values feed normalization.
        if (suffix.isEmpty() && amount.isMissingNode && (key == "energy-kcal" || key == "energy-kj")) {
            val computed = raw.path("value_computed").number() ?: return null
            if (computed.signum() < 0) return null
            continue
        }
        result[key] = amount.number()?.takeIf { it.signum() >= 0 } ?: return null
    }
    return Nutrients.normalize(result, basis)
}

private fun JsonNode.tags(field: String) = path(field).mapNotNull {
    if (it.isString) it.asString() else it.textValue("id")
}

internal fun JsonNode.food(base: Base, n: Nutrients, serving: Portion? = portion(false)): Food? {
    val name = textValue("product_name_ru") ?: textValue("product_name") ?: return null
    val code = textValue("code") ?: return null
    if (name.length > 200 || !Barcode.valid(code)) return null
    val brands = (textValue("brands")?.split(",").orEmpty() + tags("brands") + tags("brands_tags"))
        .map { it.trim().removePrefix("xx:") }.filter { it.length in 1..200 }.distinct().take(12)
    val categories = tags("categories") + tags("categories_tags")
    val category = when {
        "en:yogurts" in categories -> "YOGURT"
        "en:milks" in categories -> "MILK"
        "en:dairies" in categories -> "DAIRY"
        "en:fruits" in categories -> "FRUIT"
        "en:beverages" in categories -> "DRINK"
        else -> "GENERIC"
    }
    val russian = "en:russia" in tags("countries") || "en:russia" in tags("countries_tags")
    return Food(code, name, brands.firstOrNull(), base, n, serving?.takeIf { it.unit == base },
        portion(true)?.takeIf { it.unit == base }, category, russian, brands)
}
