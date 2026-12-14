package com.cookie.meal_planner.security

import com.cookie.meal_planner.MealPlannerFailure
import com.cookie.meal_planner.application.*
import com.cookie.meal_planner.persistence.MealPlannerDatabase
import jakarta.servlet.http.HttpServletRequest
import com.cookie.platform.web.validateCommandKey
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Instant

class Access(val period: PlanningPeriod, val jwt: String, val until: Instant) {
    val account get() = period.accountId
    fun check(now: Instant) {
        if (now >= until) throw MealPlannerFailure("INVALID_ACCESS_TOKEN",401)
        if (!period.covers(now)) throw MealPlannerFailure("PRO_REQUIRED",403)
    }
}

@Component
@ConditionalOnProperty(name=["cookie.meal-planner.mode"],havingValue="api",matchIfMissing=true)
class PlanningAccess(
    private val tokens: IdentityTokens, private val provider: PlanningEntitlementProvider, private val clock: Clock,
    private val jobs: com.cookie.meal_planner.persistence.GenerationJobs,
    private val db: MealPlannerDatabase, private val request: HttpServletRequest,
) {
    fun authenticate(): Access {
        val header = request.getHeaders("Authorization").toList().singleOrNull()
        if (header == null || !header.startsWith("Bearer ")) throw MealPlannerFailure("INVALID_ACCESS_TOKEN",401)
        val jwt = header.drop(7)
        val principal = tokens.authenticate(jwt)
        request.validateCommandKey()
        val entitlement = provider.period(principal.accountId) ?: throw MealPlannerFailure("PRO_REQUIRED",403)
        return Access(entitlement,jwt,principal.validUntil).also {
            if (!entitlement.covers(clock.instant())) jobs.withdraw(entitlement)
            it.check(clock.instant())
            jobs.synchronize(entitlement)
        }
    }

    fun <T : Any> transact(access: Access, write: Boolean = false, action: () -> T) =
        db.forAccount(access.account, write) {
            access.check(clock.instant())
            jobs.checkCurrent(access.period)
            action()
        }
}
