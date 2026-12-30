package com.cookie.nutrition

import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.math.RoundingMode

private val inputDecimal = Regex("[0-9]{1,7}([.][0-9]{1,6})?")
private val recipeDecimal = Regex("[0-9]{1,160}([.][0-9]{1,20})?")
private val units = setOf("PIECE", "SERVING", "G", "ML", "SLICE", "PLATE", "LADLE", "GLASS", "SPOON")

internal fun inputAmount(value: JsonNode): BigDecimal {
    if (!value.isString || !inputDecimal.matches(value.asString())) invalid()
    return value.asString().toBigDecimal().also { if (it.signum() <= 0 || it > BigDecimal("1000000")) invalid() }
}

internal fun unavailable(): Nothing = throw NutritionFailure(503, "TEMPORARILY_UNAVAILABLE")

/** Never convert through an intermediate rounded quantity or the planning grid. */
internal class RecipePortions(private val s: Snapshots, private val basis: JsonNode) {
    private fun decimal(node: JsonNode, zero: Boolean = false): BigDecimal {
        if (!node.isString || !recipeDecimal.matches(node.asString())) unavailable()
        return node.asString().toBigDecimal().also { if (!zero && it.signum() == 0) unavailable() }
    }

    private val serving = decimal(basis.at("/serving/value"))
    private val batch = decimal(basis.at("/basisYield/value"))
    private val unit = basis.at("/serving/unit").asString()
    private val planned = basis.get("plannedAmount")?.let { decimal(it.path("value")) }
    private val policy = basis.get("portionPolicy")?.takeUnless { it.isNull }
    private val measures = linkedMapOf<String, ObjectNode>()

    init {
        if (unit !in setOf("PIECE", "SERVING") || unit != basis.at("/basisYield/unit").asString()) unavailable()
        if (planned != null && basis.at("/plannedAmount/unit").asString() != unit) conflict()
        if (policy == null) {
            measures[unit] = s.obj("unit" to unit, "unitsPerServing" to serving.toPlainString())
            measures["SERVING"] = s.obj("unit" to "SERVING", "unitsPerServing" to "1")
        } else {
            if (policy.path("version").asInt() != 1 || policy.path("measures").size() !in 1..9) unavailable()
            for (measure in policy.path("measures")) {
                val name = measure.path("unit").asString()
                if (name !in units || name in measures) unavailable()
                val scale = decimal(measure.path("unitsPerServing"))
                if (name == "PIECE" && unit == "PIECE" && scale.compareTo(serving) != 0 ||
                    name == "SERVING" && scale.compareTo(BigDecimal.ONE) != 0) unavailable()
                decimal(measure.path("inputStep"))
                measures[name] = s.obj("unit" to name, "unitsPerServing" to measure.path("unitsPerServing"),
                    "inputStep" to measure.path("inputStep"))
            }
            if (policy.path("primaryUnit").asString() !in measures) unavailable()
        }
        measures["BATCH_FRACTION"] = s.obj("unit" to "BATCH_FRACTION")
        if (planned != null) measures["PLAN_FRACTION"] = s.obj("unit" to "PLAN_FRACTION")
    }

    fun defaultAmount(): JsonNode {
        val primary = policy?.path("primaryUnit")?.asString() ?: unit
        val scale = decimal(measures.getValue(primary).path("unitsPerServing"))
        val value = when {
            planned != null -> try { (planned * scale).divide(serving) } catch (_: ArithmeticException) {
                return s.obj("unit" to "PLAN_FRACTION", "value" to "1")
            }
            policy != null -> decimal(policy.path("defaultAmount"))
            else -> serving
        }
        val step = measures.getValue(primary).get("inputStep")
        if (planned != null && (value > BigDecimal("1000000") || value.stripTrailingZeros().scale() > 6 ||
            step != null && value.remainder(decimal(step)).signum() != 0)) {
            return s.obj("unit" to "PLAN_FRACTION", "value" to "1")
        }
        return s.obj("unit" to primary, "value" to value.stripTrailingZeros().toPlainString())
    }

    fun calculate(amount: JsonNode): ObjectNode {
        s.fields(amount, setOf("unit", "value"), setOf("unit", "value"))
        val chosen = s.text(amount, "unit")
        val measure = measures[chosen] ?: invalid()
        val quantity = inputAmount(amount.path("value"))
        if (measure.has("inputStep") && quantity.remainder(decimal(measure.path("inputStep"))).signum() != 0) invalid()
        val (numerator, denominator) = when (chosen) {
            "PLAN_FRACTION" -> quantity * requireNotNull(planned) to batch
            "BATCH_FRACTION" -> quantity to BigDecimal.ONE
            else -> quantity * serving to batch * decimal(measure.path("unitsPerServing"))
        }
        val nutrition = s.obj()
        // Planner has the sum of individually rounded line contributions for this exact allocation.
        val exact = planned != null && (numerator * batch).compareTo(planned * denominator) == 0 &&
            basis.hasNonNull("nutrition")
        for (key in s.nutrients) {
            val total = decimal(basis.path("nutritionTotal").path(key), zero = true)
            val result = if (exact) decimal(basis.path("nutrition").path(key), zero = true)
                else (total * numerator).divide(denominator, 3, RoundingMode.HALF_UP)
            nutrition.put(key, result)
        }
        return s.obj("title" to basis.path("title"), "selection" to basis.path("selection"),
            "basisYield" to basis.path("basisYield"), "serving" to basis.path("serving"),
            "measures" to measures.values.toList(), "consumedAmount" to amount, "nutrition" to nutrition)
    }
}

internal fun Snapshots.scaledItems(saved: JsonNode, multiplier: JsonNode?): List<ObjectNode> {
    val factor = multiplier?.let(::inputAmount) ?: BigDecimal.ONE
    return saved.path("items").toList().map { item ->
        entryInput(item).also {
            val amount = it.path("amount") as ObjectNode
            amount.put("value", number(amount.path("value"), true) * factor)
        }
    }
}
