package com.cookie.food_catalog

import com.cookie.food_catalog.api.publicProduct
import com.cookie.food_catalog.domain.Base
import com.cookie.food_catalog.domain.SearchQuery
import com.cookie.food_catalog.infrastructure.off.parseSearch
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.json.JsonMapper

class OffSearchServingTest {
    private val mapper = JsonMapper.builder().build()

    private fun milk(nutrients: String, code: String = "001") = """
        {"code":"$code","product_name":"Молоко","nutrition_data_per":"serving",
         "serving_quantity":50,"serving_quantity_unit":"ml","nutriments":{$nutrients}}
    """

    private fun search(vararg hits: String) = parseSearch(
        mapper.readTree("""{"count":${hits.size},"timed_out":false,"hits":[${hits.joinToString(",")}]}"""),
        SearchQuery("Молоко")
    )

    @ParameterizedTest
    @ValueSource(strings = [
        """"energy-kcal_serving":100""",
        """"energy-kcal_100g":null,"energy-kcal_serving":100""",
        """"energy-kj_serving":418.4""",
        """"energy-kj_100g":null,"energy-kj_serving":418.4""",
        """"energy-kcal_100g":null,"energy-kj_100g":null,"energy-kcal_serving":null,"energy-kj_serving":418.4"""
    ])
    fun missingOrNullEnergyPer100UsesServing(energy: String) {
        val result = search(milk("""$energy,"proteins_serving":2,"fat_serving":1,"carbohydrates_serving":3"""))
        assertThat(result.partial).isFalse()
        val food = result.foods.single()
        assertThat(food.base).isEqualTo(Base.ML)
        val product = food.publicProduct()
        assertThat(product.measures.single().baseAmount).isEqualTo("50")
        with(product.nutritionPer100) {
            assertThat(calories).isEqualTo("200")
            assertThat(proteinG).isEqualTo("4")
            assertThat(fatG).isEqualTo("2")
            assertThat(carbsG).isEqualTo("6")
            assertThat(fiberG).isNull()
        }
    }

    @Test fun energyPer100TakesPrecedenceEvenWhenZero() {
        fun calories(energy: String) = search(milk("""$energy,"energy-kcal_serving":100""")).foods.single().nutrients.kcal
        assertThat(calories(""""energy-kcal_100g":0,"energy-kj_100g":418.4""")).isEqualByComparingTo("0")
        assertThat(calories(""""energy-kcal_100g":null,"energy-kj_100g":0""")).isEqualByComparingTo("0")
        assertThat(calories(""""energy-kcal_100g":null,"energy-kj_100g":418.4""")).isEqualByComparingTo("100")
    }

    @ParameterizedTest
    @ValueSource(strings = ["energy-kcal_100g", "energy-kj_100g"])
    fun malformedEnergyCannotBeReplacedByServing(field: String) {
        val broken = milk(""""$field":"broken","energy-kcal_serving":100""")
        assertThatThrownBy { search(broken) }.hasMessage("SOURCE_UNAVAILABLE")
        val mixed = search(broken, milk(""""energy-kcal_100g":null,"energy-kcal_serving":100""", "002"))
        assertThat(mixed.partial).isTrue()
        assertThat(mixed.foods.single().code).isEqualTo("002")
    }
}
