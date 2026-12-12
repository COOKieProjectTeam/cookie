package com.cookie.food_catalog.infrastructure.off

import com.cookie.food_catalog.domain.*
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.net.URI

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
internal fun JsonNode.portion(pack: Boolean): Portion? {
    val key = if (pack) "product_quantity" else "serving_quantity"
    val raw = textValue(if (pack) "quantity" else "serving_size")
    val match = raw?.let { Regex("""(?i)^\s*(\d+(?:[.,]\d+)?)\s*(ml|g|мл|г)\s*$""").matchEntire(it) }
    val size = match?.groupValues?.get(1)?.replace(',', '.')?.toBigDecimalOrNull()
    val amount = path(key).number() ?: size ?: return null
    if (textValue(key + "_unit")?.let { it.base() == null } == true) return null
    val unit = textValue(key + "_unit")?.base() ?: match?.groupValues?.get(2)?.base() ?: return null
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
        result[key] = amount.number()?.takeIf { it.signum() >= 0 } ?: return null
    }
    return Nutrients.normalize(result, basis)
}

private fun JsonNode.tags(field: String) = path(field).mapNotNull {
    if (it.isString) it.asString() else it.textValue("id")
}

internal fun JsonNode.food(base: Base, n: Nutrients): Food? {
    val name = textValue("product_name_ru") ?: textValue("product_name") ?: return null
    val code = textValue("code") ?: return null
    if (name.length > 200 || !Barcode.valid(code)) return null
    val brands = (textValue("brands")?.split(",").orEmpty() + tags("brands_tags"))
        .map { it.trim().removePrefix("xx:") }.filter { it.length in 1..200 }.distinct().take(12)
    val image = textValue("image_front_small_url")?.takeIf { s ->
        s.length <= 1024 && runCatching {
            val u = URI.create(s)
            u.scheme == "https" && u.host in setOf("images.openfoodfacts.org", "static.openfoodfacts.org") &&
                u.userInfo == null && u.port == -1 && u.query == null && u.fragment == null && u.path.startsWith("/images/products/")
        }.getOrDefault(false)
    }
    val categories = tags("categories_tags")
    val category = when {
        categories.any { it in setOf("en:dairies","en:yogurts","en:milks") } -> "DAIRY"
        "en:fruits" in categories -> "FRUIT"
        "en:beverages" in categories -> "DRINK"
        else -> "GENERIC"
    }
    return Food(code, name, brands.firstOrNull(), base, n, portion(false)?.takeIf { it.unit == base },
        portion(true)?.takeIf { it.unit == base }, category, image, "en:russia" in tags("countries_tags"), brands)
}
