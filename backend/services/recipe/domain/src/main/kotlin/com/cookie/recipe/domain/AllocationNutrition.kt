package com.cookie.recipe.domain

import java.math.BigDecimal
import java.math.RoundingMode.HALF_UP

/** Scale exact input fractions, then round each individual nutrient contribution once. */
fun Composition.allocationNutrition(): Map<String, Map<String, String>> = buildMap {
    for (halves in portionPolicy?.planningHalves(serving) ?: (1..4)) {
        val amount = serving.amount().multiply(halves.toBigDecimal()).divide(BigDecimal.TWO)
        if (serving.unit == "PIECE" && amount.stripTrailingZeros().scale() > 0) continue
        put(halves.toString(), nutrientNames.associateWith { nutrient ->
            lines.sumOf { line ->
                line.input.numerator.toBigDecimal().multiply(halves.toBigDecimal())
                    .multiply(line.nutritionPer100.getValue(nutrient).toBigDecimal())
                    .divide((200L * line.input.denominator * requestedServings).toBigDecimal(), 3, HALF_UP)
            }.toPlainString()
        })
    }
}
