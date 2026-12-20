package com.cookie.recipe.domain

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ProfileTest {
    @Test fun precisionAndCarbBasis() {
        check(decimal("1.0000000").toPlainString() == "1")
        check(decimal("0.000001").signum() == 1)
        for (invalid in listOf("0.0000001", "1000000.000001", "-1"))
            assertThrows<IllegalArgumentException> { decimal(invalid) }
        val values = mapOf("totalCarbohydrateG" to "17", "fiberG" to "5")
        check(canonicalNutrients(values)["carbsG"]?.toInt() == 12)
        assertThrows<IllegalArgumentException> { canonicalNutrients(values + ("carbsG" to "12")) }
        assertThrows<IllegalArgumentException> { canonicalNutrients(values + ("fiberG" to "18")) }
    }
}
