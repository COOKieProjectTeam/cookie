package com.cookie.meal_planner.application

import java.time.Instant
import java.time.LocalDate
import java.util.UUID

enum class ProStatus { ACTIVE, EXPIRED, REVOKED }

/**
 * Full access snapshot. [revision] increases across all periods of the account.
 * [validFrom] identifies the start of uninterrupted access. Renewals retain it to the
 * nanosecond even if [subscriptionPeriodId] changes. A new purchase after any break
 * has a new [validFrom], including when the preceding revocation has not arrived.
 */
data class PlanningPeriod(
    val accountId: UUID, val subscriptionPeriodId: UUID, val validFrom: Instant,
    val validUntil: Instant, val revision: Long, val status: ProStatus,
) {
    init { require(validFrom < validUntil && revision > 0) }
    fun covers(now: Instant) = status == ProStatus.ACTIVE && now >= validFrom && now < validUntil
}

data class Duty(
    val jobId: UUID, val grantId: UUID, val cycleId: UUID, val weekStart: LocalDate, val weekEnd: LocalDate,
) {
    init { require(weekEnd == weekStart.plusDays(6)) }
}

fun interface PlanningEntitlementProvider {
    fun period(account: UUID): PlanningPeriod?
}

fun interface PlanningGrantProvider {
    fun grant(period: PlanningPeriod, duty: Duty?, scope: String): String
}
