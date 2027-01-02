package com.cookie.nutrition

import org.assertj.core.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.ObjectMapper

class RecipePortionsTest {
    private val s = Snapshots(ObjectMapper())
    private val basis = s.mapper.readTree("""{
        "title":"Syrniki","selection":{},"serving":{"value":"2","unit":"PIECE"},
        "basisYield":{"value":"8","unit":"PIECE"},"plannedAmount":{"value":"4","unit":"PIECE"},
        "nutritionTotal":{"calories":"800","proteinG":"24","fatG":"12","carbsG":"80","fiberG":"1"},
        "portionPolicy":{"version":1,"primaryUnit":"PIECE","defaultAmount":"3",
          "measures":[{"unit":"PIECE","unitsPerServing":"2","inputStep":"0.5"}],
          "planning":{"min":"2","max":"6","step":"1"}}}""")
    private fun amount(value: String, unit: String = "PIECE") = s.obj("value" to value, "unit" to unit)

    @Test fun portionsAreIndependentOfPlanningGridAndYield() {
        val portions = RecipePortions(s,basis)
        assertThat(portions.defaultAmount()).isEqualTo(amount("4"))
        fun kcal(value: String, unit: String = "PIECE") =
            portions.calculate(amount(value,unit)).at("/nutrition/calories").decimalValue()
        assertThat(kcal("2.5")).isEqualByComparingTo("250")
        assertThat(kcal("10")).isEqualByComparingTo("1000")
        assertThat(kcal("0.5","PLAN_FRACTION")).isEqualByComparingTo("200")
        assertThat(kcal("0.5","BATCH_FRACTION")).isEqualByComparingTo("400")
        for (invalid in listOf("0","2.73","-1","1e5","0.0000001","1000001"))
            assertThatThrownBy { kcal(invalid) }.isInstanceOf(NutritionFailure::class.java)
    }

    @Test fun fullLegacyAssignmentCanExceedSingleInputLimit() {
        val legacy = basis.deepCopy() as tools.jackson.databind.node.ObjectNode
        legacy.remove("portionPolicy")
        legacy.set("plannedAmount", amount("1200000"))
        legacy.set("serving", amount("600000"))
        legacy.set("basisYield", amount("1200000"))
        val portions = RecipePortions(s,legacy)
        assertThat(portions.defaultAmount()).isEqualTo(amount("1","PLAN_FRACTION"))
        assertThat(portions.calculate(portions.defaultAmount()).at("/nutrition/calories").decimalValue())
            .isEqualByComparingTo("800")
    }

    @Test fun onlyKnownEquivalentsConvert() {
        val soup = s.mapper.readTree("""{
            "title":"Soup","selection":{},"serving":{"value":"1","unit":"SERVING"},
            "basisYield":{"value":"3","unit":"SERVING"},
            "nutritionTotal":{"calories":"500","proteinG":"24","fatG":"12","carbsG":"80","fiberG":"1"},
            "portionPolicy":{"version":1,"primaryUnit":"PLATE","defaultAmount":"1","measures":[
                {"unit":"PLATE","unitsPerServing":"1","inputStep":"0.5"},
                {"unit":"ML","unitsPerServing":"350","inputStep":"1"}]}}""")
        val portions = RecipePortions(s,soup)
        assertThat(portions.defaultAmount()).isEqualTo(amount("1","PLATE"))
        val half = portions.calculate(amount("0.5","PLATE")).path("nutrition")
        assertThat(half).isEqualTo(portions.calculate(amount("175","ML")).path("nutrition"))
        assertThat(half.path("calories").decimalValue()).isEqualByComparingTo("83.333")
        for (unit in listOf("G","LADLE","PLAN_FRACTION"))
            assertThatThrownBy { portions.calculate(amount("1",unit)) }.isInstanceOf(NutritionFailure::class.java)
    }
}
