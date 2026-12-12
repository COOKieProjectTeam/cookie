package com.cookie.food_catalog

import com.cookie.food_catalog.application.*
import com.cookie.food_catalog.domain.*
import com.cookie.food_catalog.infrastructure.off.*
import org.junit.jupiter.api.Test
import org.assertj.core.api.Assertions.*
import tools.jackson.databind.json.JsonMapper

class BarcodeLookupTest {
    private val mapper = JsonMapper.builder().build()
    private val raw = """{"status":"success","result":{"id":"product_found"},"errors":[],"product":{
        "code":"0034000470693","product_name_ru":"Молоко","serving_quantity":150,"serving_quantity_unit":"ml",
        "nutrition":{"aggregated_set":{"preparation":"as_sold","per":"100ml",
        "nutrients":{"energy-kj":{"value":225,"unit":"kJ"},"proteins":{"value":0}}}}}}"""

    @Test fun barcodeNormalization() {
        assertThat(Barcode.key("034000470693")).isEqualTo("0034000470693")
        assertThat(Barcode.key("00000000001")).isEqualTo("00000001")
        for (code in listOf("0099990000137","0099990000020","9".repeat(32))) assertThat(Barcode.valid(code)).isTrue()
        for (code in listOf("","1".repeat(33),"１２","3.4")) assertThat(Barcode.valid(code)).isFalse()
    }

    @Test fun productMapping() {
        val food = product(mapper.readTree(raw),"034000470693")
        assertThat(food.base).isEqualTo(Base.ML)
        assertThat(food.nutrients.kcal).isEqualByComparingTo("53.776291")
        assertThat(food.nutrients.protein).isEqualByComparingTo("0")
        assertThat(food.nutrients.fat).isNull()
        assertThatThrownBy { product(mapper.readTree(raw), "42") }.hasMessage("SOURCE_UNAVAILABLE")
        assertThatThrownBy { product(mapper.readTree(raw.replace("as_sold","prepared")), food.code) }.hasMessage("FOOD_NOT_USABLE")
        assertThatThrownBy { product(mapper.readTree(raw.replace("energy-kj","unknown")), food.code) }.hasMessage("FOOD_NOT_USABLE")
    }

    @Test fun cacheHitUsesCanonicalCode() {
        var calls = 0
        val cache = object : CardCache {
            val entries = mutableMapOf<String, Food>()
            override fun read(key: String) = entries[key]
            override fun save(key: String, food: Food) { entries[key] = food }
        }
        val lookup = Lookup({ calls++; product(mapper.readTree(raw), it) }, cache, object : Budget {
            override fun <T : Any> load(source: String, key: String, cached: () -> T?, request: () -> T) = cached() ?: request()
        })
        assertThat(lookup.card("034000470693")).isEqualTo(lookup.card("0034000470693"))
        assertThat(calls).isOne()
    }
}
