package com.cookie.health.internalapi

import com.cookie.contracts.planning.Assignment
import com.cookie.contracts.planning.GrantKeysUnavailable
import com.cookie.contracts.planning.InvalidGrant
import com.cookie.contracts.planning.PlanningGrantVerifier
import com.cookie.health.HealthFailure
import com.cookie.health.config.HealthProperties
import com.cookie.health.generated.internalapi.api.HealthPlanningApi
import com.cookie.health.generated.internalapi.model.*
import com.cookie.health.persistence.HealthGoals
import com.cookie.health.security.IdentityTokens
import com.cookie.platform.web.security.InvalidWorkloadToken
import com.cookie.platform.web.security.WorkloadKeysUnavailable
import com.cookie.platform.web.security.WorkloadTokenVerifier
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

@Controller
class HealthPlanningController(
    private val request: HttpServletRequest,
    private val goals: HealthGoals,
    private val tokens: IdentityTokens,
    private val mapper: ObjectMapper,
    properties: HealthProperties,
    clock: Clock,
) : HealthPlanningApi {
    init {
        require(properties.workloadIssuer.isBlank() == properties.workloadJwksPath.isBlank())
        require(properties.planningIssuer.isBlank() == properties.planningJwksPath.isBlank())
        require(properties.issuer != properties.workloadIssuer)
        if (properties.planningIssuer.isNotBlank()) {
            require(properties.planningIssuer !in setOf(properties.issuer, properties.workloadIssuer))
            require(properties.planningJwksPath != properties.workloadJwksPath)
        }
    }

    private val workload = properties.workloadIssuer.takeIf { it.isNotBlank() }?.let {
        WorkloadTokenVerifier(URI.create(it), "health", Path.of(properties.workloadJwksPath), clock)
    }
    private val grants = properties.planningIssuer.takeIf { it.isNotBlank() }?.let {
        PlanningGrantVerifier(URI.create(it), "health", Path.of(properties.planningJwksPath), clock)
    }

    private fun denied(): Nothing = throw HealthFailure("PLANNING_DENIED", 403)
    private fun unavailable(): Nothing = throw HealthFailure("AUTHENTICATION_UNAVAILABLE", 503)

    private fun planner(scheduled: Boolean): Instant {
        val auth = request.getHeaders("Authorization").toList().singleOrNull()
        if (auth == null || !auth.startsWith("Bearer ")) throw HealthFailure("INVALID_WORKLOAD", 401)
        val verifier = workload ?: unavailable()
        return try {
            val caller = verifier.authenticate(auth.drop(7))
            if (caller.subject != "meal_planner") denied()
            val delegated = request.getHeaders("X-Cookie-User-Token").toList()
            val background = request.getHeaders("X-Cookie-Planning-Grant").toList()
            if (scheduled) {
                if (delegated.isNotEmpty() || background.singleOrNull().isNullOrBlank()) denied()
            } else if (background.isNotEmpty() || delegated.singleOrNull().isNullOrBlank()) denied()

            val identity = tokens.trustedKeys().map { it.w }.toSet()
            val workers = verifier.trustedKeys().map { it.w }.toSet()
            if (identity.isEmpty() || identity.intersect(workers).isNotEmpty()) unavailable()
            if (scheduled && (grants ?: unavailable()).trustedKeys().any { it.w in identity || it.w in workers })
                unavailable()
            caller.validUntil
        } catch (_: InvalidWorkloadToken) {
            throw HealthFailure("INVALID_WORKLOAD", 401)
        } catch (_: WorkloadKeysUnavailable) { unavailable() }
          catch (_: GrantKeysUnavailable) { unavailable() }
    }

    override fun getHealthPlanningGoals(xCookieUserToken: String, goalWindow: GoalWindow,
                                        traceparent: String?): ResponseEntity<HealthPlanningGoals> {
        val limit = planner(scheduled = false)
        val user = try {
            tokens.authenticate(xCookieUserToken)
        } catch (e: HealthFailure) {
            if (e.status == 401) denied()
            throw e
        }
        if (user.accountId != goalWindow.accountId) denied()
        require(goalWindow.weekEnd == goalWindow.weekStart.plusDays(6))
        return week(user.accountId, goalWindow.weekStart, minOf(limit, user.validUntil))
    }

    override fun getScheduledHealthPlanningGoals(xCookiePlanningGrant: String, scheduledGoalWindow: ScheduledGoalWindow,
                                                  traceparent: String?): ResponseEntity<HealthPlanningGoals> {
        val limit = planner(scheduled = true)
        val task = with(scheduledGoalWindow) { Assignment(accountId, jobId, cycleId, weekStart, weekEnd) }
        val grant = try {
            (grants ?: unavailable()).verify(xCookiePlanningGrant, "health.planning.scheduled", task.accountId, task)
        } catch (_: InvalidGrant) { denied() }
          catch (_: GrantKeysUnavailable) { unavailable() }
        return week(grant.accountId, task.weekStart, minOf(limit, grant.validUntil))
    }

    private fun week(account: UUID, start: LocalDate, until: Instant): ResponseEntity<HealthPlanningGoals> {
        require(start.year in 1..9999 && start.plusDays(6).year <= 9999)
        val (accepted, byDate) = goals.planning(account, start, until)
        val days = List(7) { index ->
            val date = start.plusDays(index.toLong())
            // Never disclose weight, intent, measurements, calculation parameters or reasons to Planner.
            val goal = byDate[date]?.filterKeys { it in planningFields }?.let {
                mapper.convertValue(it, HealthPlanningTargets::class.java)
            }
            HealthPlanningDay(date, goal)
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(HealthPlanningGoals(account, accepted, days))
    }

    private val planningFields = setOf("id", "revision", "effectiveFrom", "outcome",
        "calories", "proteinG", "fatG", "carbsG", "fiberG")
}
