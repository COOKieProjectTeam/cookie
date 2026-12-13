package com.cookie.recipe.domain

import java.math.BigDecimal

fun decimal(text: String, positive: Boolean = false): BigDecimal {
    require(text.matches(Regex("""[0-9]{1,7}(\.[0-9]{1,20})?""")))
    return text.toBigDecimal().stripTrailingZeros().also {
        require(it.scale() <= 6 && it <= BigDecimal("1000000") && (!positive || it.signum() > 0))
    }
}

val nutrientNames = listOf("calories", "proteinG", "fatG", "carbsG", "fiberG")

fun canonicalNutrients(values: Map<String, String>): Map<String, BigDecimal> {
    val parsed = values.mapValues { decimal(it.value) }.toMutableMap()
    val total = parsed.remove("totalCarbohydrateG")
    if (total != null) {
        require("carbsG" !in parsed)
        parsed["fiberG"]?.let { fiber -> parsed["carbsG"] = (total - fiber).also { require(it.signum() >= 0) } }
    }
    return parsed
}
