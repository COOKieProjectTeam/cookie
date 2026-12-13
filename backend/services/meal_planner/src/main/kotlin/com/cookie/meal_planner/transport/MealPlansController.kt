package com.cookie.meal_planner.transport

import com.cookie.meal_planner.generated.api.MealPlanApi
import com.cookie.meal_planner.security.PlanningAccess
import com.cookie.meal_planner.persistence.PlanRepository
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import java.time.LocalDate

@Controller
@ConditionalOnProperty(name=["cookie.meal-planner.mode"],havingValue="api",matchIfMissing=true)
class MealPlansController(
    private val access: PlanningAccess, private val plans: PlanRepository,
) : MealPlanApi {
    override fun getMealPlanByDate(date: LocalDate) = access.authenticate().let { caller ->
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
            access.transact(caller) { plans.calendar(caller.period, date) })
    }
}
