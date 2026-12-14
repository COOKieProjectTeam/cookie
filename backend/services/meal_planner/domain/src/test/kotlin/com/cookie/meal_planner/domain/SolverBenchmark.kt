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

    @Test fun heterogeneousAndSparsePools() {
        val restrictions=listOf("VEGAN","VEGETARIAN","GLUTEN_FREE","LACTOSE_FREE","PESCATARIAN")
        val macros=mapOf("BALANCED" to listOf(100,70,250),"HIGH_PROTEIN" to listOf(145,60,220),
            "LOW_CARB" to listOf(130,100,120),"KETO" to listOf(100,160,40))
        for ((profile,values) in macros) for (stress in listOf(false,true)) {
            val (protein,fat,carbs)=values
            val targets=listOf(2000,protein,fat,carbs).mapIndexed { i,v ->
                if (i==3 && profile in setOf("LOW_CARB","KETO")) Target(null,v.toBigDecimal())
                else Target((v-12).toBigDecimal(),(v+12).toBigDecimal(),v.toBigDecimal())
            }
            val excluded=java.util.UUID.nameUUIDFromBytes("excluded".toByteArray())
            val safety=if(stress) restrictions.toSet() else setOf(restrictions[profile.length%5])
            val week=WeekInput(ZoneOffset.UTC,(0..6).map { GoalDay(start.plusDays(it.toLong()),targets) },
                Meal.entries.toList(),restrictions=safety,allergies=setOf("MILK","SOY","FISH"),excluded=setOf(excluded))
            val cards=(0 until 300).map { index ->
                val meal=Meal.entries[index%4]
                val known=index<32
                val change=if (known) 0 else index%41-20
                val w=meal.weight
                val n=nutrients(20*w+change*3,protein*w/100,fat*w/100,carbs*w/100)
                candidate("varied-$profile-$index",n,24*(index%4+1),1+index%4).copy(
                    meals=setOf(meal),restrictions=if (known || !stress) safety else setOf(restrictions[index%5]),
                    allergens=if(!known && index%7==0) setOf("MILK") else emptySet(),
                    ingredients=if(!known && index%13==0) setOf(excluded) else emptySet(),
                    favorite=known,difficulty=Difficulty.entries[index%3],activeSeconds=if(known) 60 else 1800+index*10,
                    totalSeconds=5000+index*20,verified=known || index%17!=0,mealPrep=index%3==0)
            }
            val digest=java.security.MessageDigest.getInstance("SHA-256").digest(cards.joinToString().toByteArray())
            val solver=WeeklySolver()
            val times=(1L..30L).map { seed ->
                val before=System.nanoTime()
                val found=solver.solve(week,cards,seed)
                check(found.menus.isNotEmpty() && found.menus.all { PlanValidator.valid(week,it) }) {
                    "$profile stress=$stress seed=$seed error="+found.error
                }
                (System.nanoTime()-before)/1_000_000L
            }.sorted()
            println("profile=$profile sparse=$stress n=30 p50Ms="+times[14]+" p95Ms="+times[28]+
                " maxMs="+times.last()+" sha256="+java.util.HexFormat.of().formatHex(digest))
        }
    }
}
