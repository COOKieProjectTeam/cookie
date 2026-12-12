package com.cookie.food_catalog.domain

import java.math.BigDecimal
import java.math.RoundingMode.HALF_UP

class CatalogFailure(val code: String, val status: Int, val retry: Long? = null) : RuntimeException(code)
fun unavailable(): Nothing = throw CatalogFailure("SOURCE_UNAVAILABLE", 503)

object Barcode {
    private val pattern = Regex("[0-9]{1,32}")
    fun valid(value: String) = pattern.matches(value)
    fun key(value: String): String {
        if (!valid(value)) throw CatalogFailure("INVALID_INPUT", 400)
        val digits = value.trimStart('0')
        return digits.padStart(if (digits.length <= 8) 8 else 13, '0')
    }
}

enum class Base { G, ML }
data class Portion(val name: String, val amount: BigDecimal, val unit: Base)
data class Nutrients(
    val kcal: BigDecimal, val protein: BigDecimal?, val fat: BigDecimal?,
    val carbs: BigDecimal?, val fiber: BigDecimal?, val total: BigDecimal?,
) {
    fun availableCarbs() = carbs ?: total?.let { t -> fiber?.let { t - it } }
    companion object {
        fun normalize(values: Map<String, BigDecimal>, basis: BigDecimal): Nutrients? {
            if (!basis.inRange() || basis.signum() == 0) return null
            val hundred = BigDecimal(100)
            val energy = values["energy-kcal"] ?: values["energy-kj"] ?: return null
            val divisor = if ("energy-kcal" in values) BigDecimal.ONE else BigDecimal("4.184")
            fun per(key: String) = values[key]?.multiply(hundred)?.divide(basis, 6, HALF_UP)
            val total = if ("carbohydrates" in values) null else per("carbohydrates-total")
            val fiber = per("fiber")
            if (fiber != null && per("carbohydrates-total")?.let { fiber > it } == true) return null
            val kcal = energy.multiply(hundred).divide(basis * divisor, 6, HALF_UP)
            val components = listOf(kcal, per("proteins"), per("fat"), per("carbohydrates"), fiber, total)
            if (components.filterNotNull().any { !it.inRange() }) return null
            return Nutrients(kcal, components[1], components[2], components[3], fiber, total)
        }
    }
}

fun BigDecimal.inRange() = signum() >= 0 && this <= BigDecimal(1_000_000) && stripTrailingZeros().scale() <= 6
data class Food(
    val code: String, val name: String, val brand: String?, val base: Base, val nutrients: Nutrients,
    val serving: Portion?, val pack: Portion?, val category: String, val image: String?,
    val russian: Boolean = false, val brands: List<String> = emptyList(),
)
