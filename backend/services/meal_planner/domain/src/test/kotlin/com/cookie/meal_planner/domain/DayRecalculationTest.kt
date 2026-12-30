package com.cookie.meal_planner.domain

import java.time.LocalDate
import java.util.UUID
import java.math.BigDecimal
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class DayRecalculationTest {
    @Test fun catalogAndSessionEnergyBasis() {
        for((amount,yield,expected) in listOf(Triple(3,27,240),Triple(3,24,270),Triple(2,24,180)))
            assertEquals(0,DayRecalculation.energy(2160.toBigDecimal(),amount.toBigDecimal(),yield.toBigDecimal())
                .compareTo(expected.toBigDecimal()))
        assertEquals(listOf(4,4,2),DayRecalculation.fit(listOf(4,4,4),2,10.toBigDecimal(),setOf(0,1),listOf(1,2,3,4)))
        assertNull(DayRecalculation.fit(listOf(4,4,4),2,10.toBigDecimal(),setOf(0,1,2),listOf(1,2,3,4)))
    }

    @Test fun fitUsesOnlyReviewedSizesAndKeepsProtectedAmounts() {
        val sizes=listOf(4,8,12)
        assertEquals(listOf(8,4),DayRecalculation.fit(listOf(8,12),1,7.toBigDecimal(),setOf(0),sizes))
        assertNull(DayRecalculation.fit(listOf(8,12),1,5.toBigDecimal(),setOf(0),sizes))
    }

    @Test fun cookedFirstAndUnknownMacros() {
        val id=UUID.randomUUID()
        val cook=UUID.randomUUID()
        val portion=Nutrition.ZERO.copy(calories=100.toBigDecimal())
        val day=GoalDay(LocalDate.parse("2026-12-14"),listOf(Target(200.toBigDecimal(),200.toBigDecimal()))+
            List(3) { Target(null,BigDecimal.TEN) })
        val facts=DayFacts(4,portion,emptySet(),"reference")
        val kept=DayOption(id,UUID.randomUUID(),cook,"old",2,BigDecimal.ONE,portion,false,false,8.0)
        val replacement=kept.copy(cook=null,digest="new",newCook=true,replacement=true,preference=0.0)
        val options=listOf(listOf(replacement,kept))
        fun choose(input:DayFacts,capacity:Int)=DayRecalculation.solve(day,input,options,mapOf(cook to capacity.toBigDecimal()))
        assertEquals(kept,choose(facts,1)!!.selected.single())
        assertEquals(replacement,choose(facts,0)!!.selected.single())
        assertNull(choose(facts.copy(consumed=null),1))
        assertNull(choose(facts.copy(protected=setOf(id)),1))
    }
}
