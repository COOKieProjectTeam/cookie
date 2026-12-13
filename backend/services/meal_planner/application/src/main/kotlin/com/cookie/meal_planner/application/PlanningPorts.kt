package com.cookie.meal_planner.application

import java.time.Instant
import java.time.LocalDate
import java.util.UUID

data class PlanningPeriod(
    val accountId: UUID, val subscriptionPeriodId: UUID, val validFrom: Instant,
    val validUntil: Instant, val revision: Long, val active: Boolean, val assignments: List<Duty>,
) {
    init { require(validFrom < validUntil && revision > 0) }
    fun covers(now: Instant) = active && now >= validFrom && now < validUntil
}

data class Duty(
    val jobId: UUID, val grantId: UUID, val cycleId: UUID, val weekStart: LocalDate, val weekEnd: LocalDate,
) {
    init { require(weekEnd == weekStart.plusDays(6)) }
}

interface PlanningEntitlementProvider {
    fun periods(): List<PlanningPeriod>
    fun period(account: UUID) = periods().singleOrNull { it.accountId == account }
}

fun interface PlanningGrantProvider {
    fun grant(period: PlanningPeriod, job: UUID?, scope: String): String
}
