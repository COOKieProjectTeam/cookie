package com.cookie.recipe.domain

enum class RecipeAccessPolicy {
    SUMMARY, AUTHOR, FULL;

    fun allows(isDefault: Boolean, selection: Selection): Boolean =
        this == FULL || (this == AUTHOR && isDefault && selection.excludedLineIds.isEmpty() &&
            selection.choiceSelections.isEmpty() && selection.quantitySteps.isEmpty())

    fun capabilities() = mapOf(
        "canViewComposition" to (this != SUMMARY), "canViewSteps" to (this != SUMMARY),
        "canCustomize" to (this == FULL), "canCook" to (this != SUMMARY),
        "canUseForShopping" to (this != SUMMARY), "canUseForDiary" to (this != SUMMARY),
    )

    companion object {
        fun forCard(type: String, demo: Boolean, verifiedPro: Boolean) = when {
            demo || verifiedPro -> FULL
            type == "BUILDER" -> AUTHOR
            else -> SUMMARY
        }
    }
}
