package com.cookie.recipe.domain

enum class RecipeAccessPolicy {
    SUMMARY, AUTHOR, FULL;

    fun allows(isDefault: Boolean, selection: Selection): Boolean =
        this == FULL || (this == AUTHOR && isDefault && selection.excludedLineIds.isEmpty() &&
            selection.choiceSelections.isEmpty() && selection.quantitySteps.isEmpty())

    companion object {
        fun forCard(type: String, demo: Boolean, verifiedPro: Boolean) = when {
            demo || verifiedPro -> FULL
            type == "BUILDER" -> AUTHOR
            else -> SUMMARY
        }
    }
}
