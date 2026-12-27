package com.cookie.meal_planner.domain

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import java.time.ZoneOffset
import kotlin.random.Random

class WeeklySolverExhaustiveReferenceTest {
    @Test fun smallCatalogsMatchIndependentEnumeration() {
        val random = Random(4001)
        repeat(75) { seed ->
            val days = (0..6).map { day ->
                val target = random.nextInt(1,8)*50
                val range = Target((target-25).toBigDecimal(),(target+25).toBigDecimal())
                GoalDay(start.plusDays(day.toLong()),listOf(range)+List(3) { Target(null,100.toBigDecimal()) },
                    skip=day>3,filled=setOf(Meal.LUNCH))
            }
            val week = WeekInput(ZoneOffset.UTC,days,listOf(Meal.LUNCH,Meal.DINNER))
            val cards = (0..2).map {
                candidate(it.toString(),nutrients(100*random.nextInt(1,4),2,2,2),random.nextInt(1,5)*24,
                    random.nextInt(1,3))
            }
            // Independent enumeration for one outstanding slot on each of four UTC dates.
            val pick = IntArray(4)
            val size = IntArray(4)
            fun enumerate(i:Int): Boolean {
                if (i==4) return cards.indices.all { id ->
                    val dates = pick.indices.filter { pick[it]==id }
                    dates.isEmpty() || (dates.sumOf { size[it] } % 2 == 0 &&
                        (dates.last()-dates.first()+1)*24 <= cards[id].policy!!.hours)
                }
                for (id in cards.indices) for (half in 1..4) {
                    if (cards[id].servingSize*half%2!=0) continue
                    val value = cards[id].nutrition.getValue(half).calories
                    val goal = days[i].targets.first()
                    if (value<goal.low!! || value>goal.high!!) continue
                    pick[i]=id
                    size[i]=half
                    if (enumerate(i+1)) return true
                }
                return false
            }
            val expected = enumerate(0)
            val actual = WeeklySolver().solve(week,cards,seed.toLong())
            assertEquals(expected,actual.menus.isNotEmpty(),"seed=$seed")
            check(actual.menus.all { PlanValidator.valid(week,it) && it.allocations.all { row -> row.slot.day<=3 } })
        }
    }

    @Test fun exactlyEightDailyCombinations() {
        val (week,cards) = golden()
        val before = week.days.map { day ->
            cards.sumOf { card -> listOf(2,4).count { day.accepts(day.fixed+card.nutrition.getValue(it)) } }
        }
        assertEquals(listOf(2,2,2,1,1,1,1),before)
        assertEquals(8,before.reduce(Int::times))
    }
}
