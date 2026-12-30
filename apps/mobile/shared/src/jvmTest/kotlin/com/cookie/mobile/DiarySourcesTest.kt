package com.cookie.mobile

import com.cookie.mobile.food.plannedDiarySource
import com.cookie.mobile.generated.model.MealPlanDay
import com.cookie.mobile.generated.model.MealPlanItem
import com.cookie.mobile.generated.model.PlannedCook
import com.cookie.mobile.generated.model.RecipeNutrition
import com.cookie.mobile.generated.model.RecipeSelection
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class DiarySourcesTest {
    @Test fun nearestMatchingAssignmentUsesItemAmountAndOnlyAnExplicitCompletedSession() {
        val selection = RecipeSelection("recipe",3,"variant",emptyList(),emptyList(),emptyList())
        val cook = PlannedCook("cook",selection,4,4,"8","PIECE","IN_PROGRESS",2,"Syrniki",
            sessionId="session",sessionVersion=5)
        val item = MealPlanItem("today","cook","BREAKFAST",1,"2","4","PIECE",
            RecipeNutrition("400","12","5","40","0.5"),"PLANNED","AVAILABLE")
        val today = LocalDate.parse("2026-10-21")
        val days = listOf(
            MealPlanDay("plan",7,LocalDate.parse("2026-10-20"),"ORDINARY",listOf(item.copy(planItemId="old",amount="2"))),
            MealPlanDay("plan",7,today,"ORDINARY",listOf(item.copy(plannedCookId="other"),item)),
        )
        val source = requireNotNull(plannedDiarySource(days,cook,today))
        assertEquals("4",source.plannedAmount?.value)
        assertEquals(selection,source.selection)
        assertNull(source.cookingSessionId)
        assertFailsWith<IllegalArgumentException> { plannedDiarySource(days,cook,today,useCompletedBatch=true) }
        val completed = cook.copy(status="COMPLETED")
        val previous = requireNotNull(plannedDiarySource(days,completed,today,"old",useCompletedBatch=true))
        assertEquals("2",previous.plannedAmount?.value)
        assertEquals(5L,previous.cookingSessionVersion)
        assertEquals("session",previous.cookingSessionId)
        assertNull(previous.selection)
        assertNull(plannedDiarySource(days,cook,today,"unrelated"))
    }
}
