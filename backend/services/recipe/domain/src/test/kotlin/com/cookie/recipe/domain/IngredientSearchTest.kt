package com.cookie.recipe.domain

import org.junit.jupiter.api.Test

class IngredientSearchTest {
    @Test fun equivalentTermsPreserveStateAndFat() {
        check(normalize(" МОЛОКО   2,5% ") == "молоко 2.5%")
        check(normalize("МЁД") == "мед")
        check(normalize("Рис сухой") != normalize("Рис"))
    }
}
