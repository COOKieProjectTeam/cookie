package com.cookie.meal_planner.domain

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.time.ZoneOffset
import java.util.concurrent.Executors

@Tag("benchmark")
class SolverBenchmark {
    @Test fun guaranteedMenus() {
        for (size in 2..4) for (batch in BatchPreference.entries) {
            val template = Meal.entries.take(size)
            val weights = template.sumOf { it.weight }
            val days = (0..6).map { day ->
                val ranges = listOf(20*weights,weights,weights,2*weights).map {
                    Target((it-1).toBigDecimal(),(it+1).toBigDecimal(),it.toBigDecimal())
                }
                GoalDay(start.plusDays(day.toLong()),ranges,skip=day==4 && size==3)
            }
            val input = WeekInput(ZoneOffset.UTC,days,template,batch=batch,restrictions=setOf("VEGAN"),
                allergies=setOf("MILK"),weekdayMinutes=60,weekendMinutes=80)
            val cards = (0 until 300).map { id ->
                val meal = Meal.entries[id%4]
                val w = meal.weight
                candidate("card-$id",nutrients(20*w,w,w,2*w),72,2).copy(
                    meals=setOf(meal),restrictions=setOf("VEGAN"),allergens=if (id%7==0) setOf("MILK") else emptySet(),
                    difficulty=Difficulty.entries[id%3],activeSeconds=id*8,totalSeconds=id*12,mealPrep=id%3==0)
            }
            val solver = WeeklySolver()
            fun run(seed: Long): Long {
                val started = System.nanoTime()
                val found = solver.solve(input,cards,seed)
                check(found.menus.isNotEmpty()) { found.error ?: "missing menu" }
                check(found.menus.all { PlanValidator.valid(input,it) })
                return (System.nanoTime()-started)/1_000_000L
            }
            val cold = run(-1)
            val times = (1L..30L).map(::run).sorted()
            println("cards=300 meals=$size batch=$batch n=30 coldMs=$cold p50Ms="+times[14]+
                " p95Ms="+times[28]+" maxMs="+times.last())
            Executors.newFixedThreadPool(2).use { pool ->
                val results = List(2) { pool.submit<Long> { run(300L+it) } }
                results.forEach { it.get() }
            }
        }
    }
}
