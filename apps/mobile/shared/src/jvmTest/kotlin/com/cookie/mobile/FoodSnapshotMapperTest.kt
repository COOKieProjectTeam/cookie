package com.cookie.mobile

import com.cookie.mobile.food.*
import com.cookie.mobile.generated.model.*
import kotlinx.serialization.json.*
import kotlin.test.*

class FoodSnapshotMapperTest {
    private val cup = CatalogMeasure(CatalogMeasure.Kind.SERVING,"Стаканчик","150")
    private val yogurt = CatalogProduct(
        CatalogSource(CatalogSource.Type.OPEN_FOOD_FACTS,"0000000000001"), "Йогурт", CatalogProduct.BaseUnit.G,
        CatalogNutritionPer100("64","8.7","2","2.8"),
        CatalogDisplayQuantity("100",CatalogDisplayQuantity.Unit.G),
        CatalogDisplayNutrition("64","8.7","2","2.8"), listOf(cup),"DAIRY",
        CatalogAttribution("OFF","https://example.test/1","ODbL","https://example.test/2","DbCL","https://example.test/3"))

    @Test fun exactDecimalAndOptionalFields() {
        val mapped = yogurt.copy(nutritionPer100 = CatalogNutritionPer100("0.000001",totalCarbohydrateG = "15",fiberG = "3"))
            .toFoodEntry("999999.999999")
        val json = foodCommandJson.encodeToJsonElement(mapped).jsonObject
        val n = json.getValue("nutritionPer100").jsonObject
        assertEquals(setOf("calories","totalCarbohydrateG","fiberG"),n.keys)
        assertFalse(n.getValue("calories").jsonPrimitive.isString)
        assertEquals("0.000001".toBigDecimal(),n.getValue("calories").jsonPrimitive.content.toBigDecimal().stripTrailingZeros())
        assertFalse("serving" in json)
        assertEquals("0000000000001",mapped.source.barcode)
        assertFails { yogurt.toFoodEntry("0.0000001") }
        assertFails { yogurt.toFoodEntry("1000000",cup) }
        assertFails { yogurt.toFoodEntry("NaN") }
        assertEquals(Amount.Unit.PIECE,yogurt.toFoodEntry("0.5",cup).amount.unit)
    }

    @Test fun newMassIsVisibleBeforeConfirming() {
        val previous = foodCommandJson.decodeFromString<RecentFoodsResponseItemsInner>("""{
            "name":"Йогурт","source":{"type":"OPEN_FOOD_FACTS","barcode":"0000000000001"},
            "lastUsedAt":"2026-10-21T12:00:00Z","baseUnit":"G","previousAmount":{"value":0.5,"unit":"PIECE"},
            "serving":{"name":"Стаканчик","baseAmount":120},
            "nutritionPer100":{"calories":"64","proteinG":"8.7","fatG":"2","carbsG":"2.8","fiberG":null},
            "nutrition":{"calories":"38.400","proteinG":"5.22","fatG":"1.2","carbsG":"1.68","fiberG":null}}""")
        assertEquals(150.0,yogurt.reselect(previous).serving?.baseAmount)
        assertEquals(0.5,yogurt.reselect(previous).amount.value)
        assertEquals(Amount(100.0,Amount.Unit.G),yogurt.copy(measures=emptyList()).reselect(previous).amount)
        assertEquals(Amount(100.0,Amount.Unit.ML),yogurt.copy(baseUnit=CatalogProduct.BaseUnit.ML).reselect(previous).amount)
    }

    @Test fun aSelectedMeasureDefaultsToOne() {
        assertEquals(FoodIllustration.GENERIC,foodIllustration("FUTURE_CATEGORY"))
        assertEquals(FoodIllustration.GENERIC,foodIllustration(null))
        assertEquals(FoodIllustration.YOGURT,foodIllustration("YOGURT"))
        val pack = CatalogMeasure(CatalogMeasure.Kind.PACKAGE,"Упаковка","600")
        assertEquals(Amount(100.0,Amount.Unit.G), yogurt.toFoodEntry().amount)
        assertEquals(Amount(1.0,Amount.Unit.PIECE), yogurt.toFoodEntry(measure = cup).amount)
        assertEquals(Amount(0.5,Amount.Unit.PIECE), yogurt.toFoodEntry("0.5", cup).amount)
        assertEquals(1.0,yogurt.copy(measures = listOf(pack)).toFoodEntry(measure = pack).amount.value)
    }

    @Test fun equivalentCodeKeepsActualOffSpelling() {
        val previous = foodCommandJson.decodeFromString<RecentFoodsResponseItemsInner>("""{
            "name":"Йогурт","source":{"type":"OPEN_FOOD_FACTS","barcode":"034000470693"},
            "lastUsedAt":"2026-10-21T12:00:00Z","baseUnit":"G","previousAmount":{"value":150,"unit":"G"},
            "nutritionPer100":{"calories":"64","proteinG":null,"fatG":null,"carbsG":null,"fiberG":null},
            "nutrition":{"calories":"96","proteinG":null,"fatG":null,"carbsG":null,"fiberG":null}}""")
        fun card(code: String) = yogurt.copy(source = yogurt.source.copy(barcode = code))
        val selected = card("0034000470693").reselect(previous)
        assertEquals("0034000470693",selected.source.barcode)
        assertEquals(150.0,selected.amount.value)
        assertEquals("034000470693",card("034000470693").reselect(previous.copy(source=selected.source)).source.barcode)
        assertFails { card("0034000470694").reselect(previous) }
    }


    @Test fun snapshotCategoryPreservesValidFutureKeysAndFallsBackForInvalidOnes() {
        assertEquals("FUTURE_CATEGORY",yogurt.copy(category="FUTURE_CATEGORY").toFoodEntry().category)
        assertEquals("GENERIC",yogurt.copy(category="new-category").toFoodEntry().category)
    }

}
