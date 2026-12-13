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

    @Test fun servingBasisComesFromTheSelectedInputSet() {
        val data = """{"status":"success","result":{"id":"product_found"},"errors":[],"product":{
            "code":"1","product_name":"Йогурт","nutrition":{"aggregated_set":{"preparation":"prepared"},
            "input_sets":[{"preparation":"as_sold","per":"serving","per_quantity":50,"per_unit":"g",
            "nutrients":{"energy-kcal":{"value":100}}}]}}}"""
        fun read(value: String) = product(mapper.readTree(value),"1")
        assertThat(read(data).nutrients.kcal).isEqualByComparingTo("200")
        assertThat(read(data).serving?.amount).isEqualByComparingTo("50")
        for (invalid in listOf(data.replace("50","0"),data.replace("50","-1"),
            data.replace("\"nutrition\"", "\"serving_size\":\"50 ml\",\"nutrition\""),
            data.replace("\"nutrition\"", "\"serving_size\":\"40 g\",\"nutrition\""))) {
            assertThatThrownBy { read(invalid) }.hasMessage("FOOD_NOT_USABLE")
        }
    }


    @Test fun conflictingProductServingCannotHideBehindTheInputSet() {
        for (size in listOf("50 ml", "40 g")) {
            val card = """{"status":"success","result":{"id":"product_found"},"errors":[],"product":{
                "code":"1","product_name":"Йогурт","serving_quantity":50,"serving_quantity_unit":"g",
                "serving_size":"$size","nutrition":{"input_sets":[{"preparation":"as_sold","per":"serving",
                "per_quantity":50,"per_unit":"g","nutrients":{"energy-kcal":{"value":100}}}]}}}"""
            assertThatThrownBy { product(mapper.readTree(card),"1") }.hasMessage("FOOD_NOT_USABLE")
        }
    }


    @Test fun unspecifiedInputDoesNotMaskAnotherSetOrBreakTheEnvelopeCheck() {
        val empty = """{"source":"packaging","preparation":"as_sold","per":"100g","per_quantity":100,
            "per_unit":"g","unspecified_nutrients":["fiber"]}"""
        val valid = """{"preparation":"as_sold","per":"100g","nutrients":{"energy-kcal":{"value":64}}}"""
        fun read(sets: String) = product(mapper.readTree("""{"status":"success","result":{"id":"product_found"},
            "errors":[],"product":{"code":"1","product_name":"Йогурт","nutrition":{
            "aggregated_set":{"preparation":"prepared"},"input_sets":[$sets]}}}"""), "1")
        for (sets in listOf("$empty,$valid", "$valid,$empty")) {
            assertThat(read(sets).nutrients.kcal).isEqualByComparingTo("64")
        }
        assertThatThrownBy { read(empty) }.hasMessage("FOOD_NOT_USABLE")
        for (broken in listOf(empty.replace("unspecified_nutrients", "nutrients"),
            empty.replace("unspecified_nutrients", "unknown"), empty.replace("""["fiber"]""", "true"))) {
            assertThatThrownBy { read(broken) }.hasMessage("SOURCE_UNAVAILABLE")
        }
    }

    @Test fun metadataOnlyAggregateFallsBackWithoutMaskingCorruptData() {
        val valid = """{"preparation":"as_sold","per":"100g","nutrients":{"energy-kcal":{"value":64}}}"""
        fun read(extra: String = "", inputs: String = "[$valid]") = product(mapper.readTree("""
            {"status":"success","result":{"id":"product_found"},"errors":[],
             "product":{"code":"1","product_name":"Йогурт","nutrition":{
               "aggregated_set":{"preparation":"as_sold","per":"100g"$extra},"input_sets":$inputs}}}
        """), "1")
        assertThat(read().nutrients.kcal).isEqualByComparingTo("64")
        assertThatThrownBy { read(inputs = "[]") }.hasMessage("FOOD_NOT_USABLE")
        for (broken in listOf(""","nutrients":[]""", ""","nutriments":null""", ""","unspecified_nutrients":true""")) {
            assertThatThrownBy { read(broken) }.hasMessage("SOURCE_UNAVAILABLE")
        }
        assertThat(read(""","source":"packaging","per_quantity":100,"per_unit":"g"""").nutrients.kcal)
            .isEqualByComparingTo("64")
        for (invalid in listOf(""","per_unit":[]""", ""","per_quantity":{}""", ""","source":false""")) {
            assertThatThrownBy { read(invalid) }.hasMessage("SOURCE_UNAVAILABLE")
        }
        assertThatThrownBy { read(""","unknown_nutrition":{"energy":64}""") }.hasMessage("SOURCE_UNAVAILABLE")
        for (invalid in listOf("{}", "[false]")) {
            assertThatThrownBy { read(inputs = invalid) }.hasMessage("SOURCE_UNAVAILABLE")
        }
    }

    @Test fun computedEnergyCannotOverrideOrReplaceDeclaredEnergy() {
        fun read(energy: String) = product(mapper.readTree("""{"status":"success","result":{"id":"product_found"},
            "errors":[],"product":{"code":"1","product_name":"Йогурт","nutrition":{"input_sets":[{
            "preparation":"as_sold","per":"serving","per_quantity":50,"per_unit":"g","nutrients":{
            "proteins":{"value":5},"fat":{"value":4},"carbohydrates":{"value":11},$energy}}]}}}"""), "1").nutrients
        val kcal = """"energy-kcal":{"value":100,"unit":"kcal"}"""
        val kj = """"energy-kj":{"value":418.4,"unit":"kJ"}"""
        val computedKj = """"energy-kj":{"value_computed":420,"unit":"kJ"}"""
        val computedKcal = """"energy-kcal":{"value_computed":99,"unit":"kcal"}"""
        for (pair in listOf("$kcal,$computedKj", "$kj,$computedKcal")) {
            val n = read(pair)
            assertThat(n.kcal).isEqualByComparingTo("200")
            assertThat(n.protein).isEqualByComparingTo("10")
            assertThat(n.fat).isEqualByComparingTo("8")
            assertThat(n.carbs).isEqualByComparingTo("22")
        }
        assertThatThrownBy { read("$computedKj,$computedKcal") }.hasMessage("FOOD_NOT_USABLE")
        assertThatThrownBy { read(kcal + "," + computedKj.replace("420","-1")) }.hasMessage("FOOD_NOT_USABLE")
        val wrongUnit = """"energy-kcal":{"value_computed":99,"unit":"g"}"""
        assertThatThrownBy { read("$kj,$wrongUnit") }.hasMessage("FOOD_NOT_USABLE")
    }

}
