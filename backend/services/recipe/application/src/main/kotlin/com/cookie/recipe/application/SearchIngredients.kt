package com.cookie.recipe.application

import com.cookie.recipe.domain.Ingredient
import com.cookie.recipe.domain.normalize
import java.util.UUID

fun interface IngredientIndex {
    fun find(term: String, after: UUID?, limit: Int): List<Ingredient>
}

class SearchIngredients(private val index: IngredientIndex) {
    fun search(query: String, after: UUID?, size: Int): List<Ingredient> {
        val term = normalize(query)
        require(term.length in 1..160 && size in 1..100)
        return index.find(term, after, size + 1)
    }
}
