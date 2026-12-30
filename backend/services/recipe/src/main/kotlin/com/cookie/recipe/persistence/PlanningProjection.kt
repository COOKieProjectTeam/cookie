package com.cookie.recipe.persistence

import com.cookie.recipe.*
import com.cookie.recipe.domain.*
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

data class ReviewedConfiguration(
    val profile: PlanningProfile, val composition: Composition, val selectionDigest: String, val reviewDigest: String,
)

// Digest must be identical for operator and runtime regardless of mapper null-inclusion settings.
private fun tools.jackson.databind.JsonNode.canonicalPlanning(): Any = when {
    isObject -> propertyNames().filterNot { path(it).isNull }.sorted().associateWith { path(it).canonicalPlanning() }
    isArray -> toList().map { it.canonicalPlanning() }
    else -> this
}

fun Publication.planningProfiles(mapper: ObjectMapper): List<ReviewedConfiguration> {
    if (!metadata.has("planningProfiles")) return emptyList()
    require(metadata.path("formatVersion").asInt() == 2 && algorithm == 1)
    val raw = metadata.rows("planningProfiles")
    require(raw.size <= variants.size + 4 && raw.map { it.text("profileKey") }.distinct().size == raw.size)
    val reviewed = raw.map { item ->
        val profile = mapper.treeToValue((item.deepCopy() as ObjectNode).also { it.remove("selection") },
            PlanningProfile::class.java)
        val vk = profile.variantKey
        fun id(kind: String, key: String) = UUID.nameUUIDFromBytes("$recipeId/$vk/$kind/$key".toByteArray())
        val variant = requireNotNull(variants.singleOrNull { it.variant.variantId == id("variant", vk) }).variant
        val data = item.path("selection")
        val selection = Selection(recipeId, version, variant.variantId,
            data.rows("excludedLineKeys").map { id("line", it.asString()) },
            data.rows("choices").map { choice ->
                ChoiceSelection(id("choice",choice.text("choiceKey")), choice.rows("lineKeys").map { id("line", it.asString()) })
            },
            data.rows("quantitySteps").map { QuantityStep(id("line",it.text("lineKey")), it.path("steps").intValue()) })
        val result = RecipeResolver(variant).resolve(selection)
        profile.verify(result)
        ReviewedConfiguration(profile, result, mapper.digest(result.selection), mapper.digest(mapper.node(listOf(algorithm, profile, result)).canonicalPlanning()))
    }
    require(reviewed.count { candidate ->
        variants.none { it.original.selection == candidate.composition.selection }
    } <= 4)
    require(reviewed.distinctBy { it.selectionDigest }.size == reviewed.size)
    return reviewed
}

fun Publication.projectPlanning(mapper: ObjectMapper, jdbc: JdbcTemplate) {
    val entries = planningProfiles(mapper)
    if (entries.isEmpty()) return
    val photo = metadata.get("photoUrl")?.let { mapOf("photoUrl" to it.asString()) }.orEmpty()
    val versions = jdbc.queryForList("""SELECT ingredient_id,ingredient_version FROM draft_ingredient_bindings
        WHERE recipe_id=? AND confirmed AND frozen IS NULL""", recipeId).associate {
        it["ingredient_id"] as UUID to (it["ingredient_version"] as Long)
    }
    jdbc.batchUpdate("""INSERT INTO recipe_planning_candidates(recipe_id,version_number,variant_id,preset_key,
        selection_digest,canonical_selection,profile,compact,review_digest,ingredient_ids,algorithm)
        VALUES (?,?,?,?,?,?::jsonb,?::jsonb,?::jsonb,?,?::uuid[],?)""", entries.map { entry ->
        val composition = entry.composition
        val policy = composition.portionPolicy?.let { mapOf("portionPolicy" to it) }.orEmpty()
        arrayOf<Any>(recipeId, version, composition.selection.variantId, entry.profile.profileKey,
            entry.selectionDigest, mapper.writeValueAsString(composition.selection),
            mapper.writeValueAsString(entry.profile), mapper.writeValueAsString(photo + policy + mapOf(
                "ingredientVersions" to composition.lines.associate { it.ingredientId to versions.getValue(it.ingredientId) },
                "title" to metadata.text("title"), "serving" to composition.serving,
                "baseServings" to composition.baseServings, "allocations" to composition.allocationNutrition())),
            entry.reviewDigest,
            composition.lines.map { it.ingredientId }.distinct().joinToString(",", "{", "}"), algorithm)
    })
}
