package com.cookie.meal_planner.domain

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.*
import java.math.BigDecimal
import java.time.*
import java.util.UUID

internal val start = LocalDate.parse("2026-12-14")
internal val zero = BigDecimal.ZERO
internal fun nutrients(vararg fields: Int): Nutrition =
    Nutrition(fields[0].toBigDecimal(),fields[1].toBigDecimal(),fields[2].toBigDecimal(),fields[3].toBigDecimal(),zero)

internal fun candidate(name: String, n: Nutrition, hours: Int = 72, pieces: Int = 1): Candidate {
    // All values in this fixture are exact. Production uses Recipe's per-line rounded vectors.
    val vector = (1..4).associateWith { units ->
        val v = n.values.map { (it*units.toBigDecimal()).divide(BigDecimal.TWO) }
        Nutrition(v[0],v[1],v[2],v[3],v[4])
    }
    return Candidate(UUID.nameUUIDFromBytes(name.toByteArray()),1,name,"review-$name",Meal.entries.toSet(),vector,
        OutputUnit.PIECE,pieces,6,Distribution(hours,"REFRIGERATED",listOf("reviewed"),true),
        emptySet(),emptySet(),emptySet(),true)
}

internal fun golden(): Pair<WeekInput,List<Candidate>> {
    val previous = listOf(nutrients(1700,87,60,203),nutrients(1720,89,60,206),nutrients(1400,68,52,165),
        nutrients(1400,62,52,171),nutrients(1420,63,52,175),nutrients(1380,64,48,173),nutrients(1680,91,60,194))
    val ranges = listOf("1900" to "2100","95" to "105","63.33" to "70","237.5" to "262.5").map { (lo,hi) ->
        Target(lo.toBigDecimal(),hi.toBigDecimal(),(lo.toBigDecimal()+hi.toBigDecimal()).divide(BigDecimal.TWO))
    }
    val days = previous.mapIndexed { i,n -> GoalDay(start.plusDays(i.toLong()),ranges,fixed=n,filled=setOf(Meal.LUNCH)) }
    val cards = listOf(candidate("C",nutrients(300,12,8,45),24).copy(favorite=true),
        candidate("A",nutrients(300,15,8,42)),candidate("B",nutrients(600,35,16,79)))
    return WeekInput(ZoneId.of("Europe/Moscow"),days,listOf(Meal.LUNCH,Meal.DINNER)) to cards
}

class WeeklySolverGoldenTest {
    @Test fun explicitChoiceMayOverrideOnlyPlannerPreferences() {
        val ingredient=UUID.randomUUID()
        val (week,cards)=golden()
        val food=cards.first().copy(ingredients=setOf(ingredient))
        val soft=week.copy(avoided=setOf(ingredient))
        assertFalse(food.eligible(soft))
        assertTrue(food.eligible(soft,explicit=true))
        assertFalse(food.eligible(soft.copy(excluded=setOf(ingredient)),explicit=true))
    }

    @Test fun weeklyGoldenBacktracking() {
        val (input,cards) = golden()
        val solver = WeeklySolver()
        val result = solver.solve(input,cards,42)
        assertEquals(result,solver.solve(input,cards.reversed(),42))
        val menu = result.menus.single()
        assertTrue(PlanValidator.valid(input,menu))
        val rows = menu.allocations.sortedBy { it.slot.day }
        assertEquals("AAABBBC",rows.joinToString("") { it.candidate.digest })
        assertEquals(mapOf("A" to 4,"B" to 3,"C" to 1),menu.cooks.associate { it.candidate.digest to it.requestedServings })
        val expected = listOf(nutrients(2000,102,68,245),nutrients(2020,104,68,248),nutrients(2000,98,68,249),
            nutrients(2000,97,68,250),nutrients(2020,98,68,254),nutrients(1980,99,64,252),nutrients(1980,103,68,239))
        assertEquals(expected,rows.map { input.days[it.slot.day].fixed + it.nutrition })
        assertEquals("TARGETS_NOT_REACHED",solver.solve(input,cards.drop(1),42).error)
        assertEquals("TARGETS_NOT_REACHED",solver.solve(input,cards.map {
            it.copy(policy=it.policy!!.copy(hours=minOf(48,it.policy.hours)))
        },42).error)
        assertEquals("SEARCH_BUDGET_EXHAUSTED",solver.solve(input,cards,42,SearchBudget(states=0)).error)
        assertEquals("SEARCH_BUDGET_EXHAUSTED",solver.solve(input,cards.drop(1),42,truncated=true).error)
        assertEquals("CATALOG_EMPTY",solver.solve(input,emptyList(),42).error)
        for (blocked in listOf(cards.first().copy(discouraged=true),cards.first().copy(allergens=setOf("MILK")),
            cards.first().copy(available=false), cards.first().copy(verified=false))) {
            val changed = input.copy(allergies=setOf("MILK"))
            assertTrue(solver.solve(changed,cards.drop(1)+blocked,42).menus.isEmpty())
        }
        check(!PlanValidator.valid(input,Menu(menu.cooks+menu.cooks.first())))
    }

    @Test fun exactHalvesAndDst() {
        val (input,_) = golden()
        val card = candidate("t",nutrients(100,10,5,12),48,2)
        assertEquals(3.toBigDecimal(),card.amount(3))
        assertFalse(card.copy(servingSize=1).permits(3))
        val rows = input.slots.take(2).map { Allocation(it,card,3) }
        assertEquals(3,CookPattern(card,rows).requestedServings)
        assertThrows(ArithmeticException::class.java) { CookPattern(card,rows.take(1)).requestedServings }
        val zone = input.copy(zone=ZoneId.of("Europe/Berlin"))
        assertFalse(card.policy!!.permits(LocalDate.parse("2026-10-24"),LocalDate.parse("2026-10-25"),zone))
        assertTrue(card.policy.permits(LocalDate.parse("2026-03-28"),LocalDate.parse("2026-03-29"),zone))
    }
}
