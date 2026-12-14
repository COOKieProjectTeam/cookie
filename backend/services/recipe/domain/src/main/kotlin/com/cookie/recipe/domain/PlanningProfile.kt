package com.cookie.recipe.domain

import java.time.Duration
import java.time.Instant
import java.util.UUID

data class DistributionPolicy(
    val allowed: Boolean, val maxElapsedHours: Int, val storageMode: String, val conditions: List<String>,
    val reheatingRequired: Boolean, val policyVersion: Int, val reviewed: Boolean,
) {
    fun validate() {
        require(reviewed && policyVersion == 1)
        if (allowed) {
            require(maxElapsedHours > 0 && storageMode in setOf("REFRIGERATED", "FROZEN", "AMBIENT"))
            require(conditions.isNotEmpty() && conditions.all(String::isNotBlank))
        } else require(maxElapsedHours == 0 && storageMode == "NONE")
    }

    fun permits(start: Instant, end: Instant) = reviewed && allowed && start < end &&
        Duration.between(start, end) <= Duration.ofHours(maxElapsedHours.toLong())
}

data class PlanningProfile(
    val profileKey: String, val variantKey: String,
    val eligibleMealTypes: List<String>, val difficulty: String, val activeSeconds: Int, val totalSeconds: Int,
    val mealPrep: Boolean, val allergensReviewed: Boolean, val confirmedAllergens: List<String>,
    val verifiedRestrictions: List<String>, val dietStyles: List<String>, val distributionPolicy: DistributionPolicy,
) {
    fun verify(composition: Composition) {
        require(eligibleMealTypes.isNotEmpty() && eligibleMealTypes.distinct() == eligibleMealTypes)
        require(verifiedRestrictions.distinct() == verifiedRestrictions && dietStyles.distinct() == dietStyles)
        require(activeSeconds in 0..totalSeconds)
        require(allergensReviewed && confirmedAllergens.sorted() == composition.allergens)
        require("GLUTEN_FREE" !in verifiedRestrictions || "GLUTEN" !in composition.allergens)
        distributionPolicy.validate()
    }
}

/** Adapt once. A proposed choice must still match a separately verified configuration. */
fun Variant.adaptForPlanning(
    original: Selection, excluded: Set<UUID>, allergens: Set<String>, approved: Collection<Selection>,
): Composition? {
    val blocked = lines.filter { it.ingredientId in excluded || it.allergens.any(allergens::contains) }
    if (blocked.any { it.mode == "FIXED" }) return null
    val ids = blocked.map { it.lineId }.toSet()
    val optional = blocked.filter { it.mode == "OPTIONAL" }.map { it.lineId }
    val resolver = RecipeResolver(this)
    val existing = original.excludedLineIds + optional
    val choices = original.choiceSelections.associateBy { it.choiceId }
    val eligible = approved.filter { it.recipeId == original.recipeId && it.recipeVersion == original.recipeVersion &&
        it.variantId == variantId }.sortedBy { it.toString() }
    val selected = eligible.firstOrNull { candidate ->
        candidate.excludedLineIds.toSet() == existing.toSet() &&
            candidate.quantitySteps == original.quantitySteps.filterNot { it.lineId in ids } &&
            this.choices.all { group ->
                val before = choices[group.choiceId]?.lineIds ?: group.defaultLineIds
                val after = candidate.choiceSelections.singleOrNull { it.choiceId == group.choiceId }?.lineIds ?: group.defaultLineIds
                if (before.none(ids::contains)) after == before else after.none(ids::contains)
            }
    } ?: return null
    return runCatching { resolver.resolve(selected) }.getOrNull()?.takeIf { result ->
        result.lines.none { it.ingredientId in excluded } && result.allergens.none(allergens::contains)
    }
}
