package com.cookie.food_catalog

import com.cookie.food_catalog.domain.*
import com.cookie.food_catalog.infrastructure.off.*
import org.assertj.core.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.time.Instant

class RussianFoodRankingTest {
    private fun item(id: String, name: String, brand: String = "Пример") = Food(id,name,brand,Base.G,
        Nutrients(10.toBigDecimal(),null,null,null,null,null),null,null,"GENERIC",true,listOf(brand))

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

    @Test fun brandCannotConsumeTheProductName() {
        val milk = item("1", "Молоко")
        val cookies = item("2", "Печенье", "Молоко")
        assertThat(SearchQuery("молоко").rank(listOf(cookies, milk))).containsExactly(milk, cookies)
    }

    @Test fun rawLengthPrecedesTokenization() {
        val max = "молоко" + "!".repeat(114)
        assertThat(SearchQuery(max).text).isEqualTo("молоко")
        assertThatThrownBy { SearchQuery("$max!") }.hasMessage("INVALID_INPUT")
    }

    @Test fun searchIndexAndProductTagsAgreeRegardlessOfOrder() {
        val mapper = JsonMapper.builder().build()
        val search = """{"count":1,"timed_out":false,"hits":[{"code":"1","product_name":"Йогурт",
            "categories":["en:dairies","en:yogurts"],"countries":["en:russia"],"brands":["xx:Пример"],
            "nutrition_data_per":"100g","nutriments":{"energy-kcal_100g":64}}]}"""
        val card = """{"status":"success","result":{"id":"product_found"},"errors":[],"product":{
            "code":"1","product_name":"Йогурт","categories_tags":["en:yogurts","en:dairies"],
            "countries_tags":[{"id":"en:russia"}],"brands":"Пример",
            "nutrition":{"aggregated_set":{"preparation":"as_sold","per":"100g",
            "nutrients":{"energy-kcal":{"value":64}}}}}}"""
        val hit = parseSearch(mapper.readTree(search),SearchQuery("йогурт")).foods.single()
        assertThat(hit.brand).isEqualTo("Пример")
        assertThat(hit.russian).isTrue()
        assertThat(hit.category).isEqualTo("YOGURT")
        assertThat(product(mapper.readTree(card),"1")).isEqualTo(hit)
        assertThat(product(mapper.readTree(card.replace("yogurts","milks")),"1").category).isEqualTo("MILK")
    }

}
