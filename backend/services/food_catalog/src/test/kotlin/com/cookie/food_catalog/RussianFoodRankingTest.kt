package com.cookie.food_catalog

import com.cookie.food_catalog.domain.*
import com.cookie.food_catalog.infrastructure.off.*
import org.assertj.core.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.time.Instant

class RussianFoodRankingTest {
    private fun item(id: String, name: String, brand: String = "Пример") = Food(id,name,brand,Base.G,
        Nutrients(10.toBigDecimal(),null,null,null,null,null),null,null,"GENERIC",null,true,listOf(brand))

    @Test fun wordsBrandTypoAndPercentage() {
        val query = SearchQuery("Пример 2,50 % йогрут зелёный")
        val target = item("1","Зеленый йогурт 2.5%")
        val results = query.rank(listOf(item("2","Йогурт 2,5 г"),item("3","Йогурт 4%"),
            target.copy(code = "4",brand = "Иной",brands = listOf("Иной")),target,target))
        assertThat(results.first()).isEqualTo(target)
        assertThat(results).hasSize(4)
        assertThat(query.expression()).contains("xx:Пример")
        assertThat(SearchQuery("соус OR *:* ! \"xx:xxx").expression()).doesNotContain("*","!"," OR *")
        assertThat(SearchQuery("помидоры").rank(listOf(item("3","Соус помидоры"),item("4","Помидоры"))).first().code).isEqualTo("4")
        assertThatThrownBy { SearchQuery("=".repeat(130)) }.hasMessage("INVALID_INPUT")
    }

    @Test fun offSearchMapping() {
        val mapper = JsonMapper.builder().build()
        val query = SearchQuery("Молоко")
        val hit = """{"code":"001","product_name":"Молоко","nutrition_data_per":"serving",
            "serving_quantity":50,"serving_quantity_unit":"ml","nutriments":{"energy-kj_100g":418.4,
            "carbohydrates-total_100g":15,"fiber_100g":3}}"""
        fun read(h: String, count: Int) = parseSearch(mapper.readTree("""{"count":$count,"timed_out":false,"hits":[$h]}"""),query)
        val mixed = read("$hit,{},$hit",3)
        assertThat(mixed.partial).isTrue()
        val food = mixed.foods.single()
        assertThat(food.base).isEqualTo(Base.ML)
        assertThat(food.nutrients.kcal).isEqualByComparingTo("100")
        assertThat(food.nutrients.availableCarbs()).isEqualByComparingTo("12")
        assertThat(read(hit.replace("_100g","_serving"),1).foods.single().nutrients.kcal).isEqualByComparingTo("200")
        assertThat(read(hit.replace("ml","oz"),1).foods).isEmpty()
        val broken = hit.replace("418.4","\"broken\"")
        assertThatThrownBy { read(broken,1) }.hasMessage("SOURCE_UNAVAILABLE")
        assertThat(read("$hit,$broken",2).partial).isTrue()
        assertThat(read("",0).partial).isFalse()
        assertThatThrownBy { read("{}",1) }.hasMessage("SOURCE_UNAVAILABLE")
        assertThat(retrySeconds("Sun, 06 Nov 1994 08:49:37 GMT", Instant.parse("1994-11-06T08:48:37Z"))).isEqualTo(60)
    }
}
