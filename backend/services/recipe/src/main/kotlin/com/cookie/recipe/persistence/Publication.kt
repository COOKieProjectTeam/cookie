package com.cookie.recipe.persistence

import com.cookie.recipe.domain.*
import com.cookie.recipe.text
import tools.jackson.databind.JsonNode
import java.util.UUID

// Earlier snapshots embedded a full Composition under perServing.
@com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
data class ServingTotals(val nutritionTotal: Map<String, String>)

data class ReviewedVariant(
    val variant: Variant,
    val original: Composition,
    val perServing: ServingTotals,
    val availableIngredientIds: List<UUID>,
    val normalizedLabel: String = normalize(variant.label),
)

data class Publication(
    val recipeId: UUID,
    val version: Long,
    val metadata: JsonNode,
    val variants: List<ReviewedVariant>,
    val algorithm: Int = 1,
    val normalizedTitle: String = normalize(metadata.text("title")),
)
