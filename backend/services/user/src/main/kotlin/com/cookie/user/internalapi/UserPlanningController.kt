package com.cookie.user.internalapi

import com.cookie.contracts.planning.*
import com.cookie.platform.web.security.*
import com.cookie.user.config.UserProperties
import com.cookie.user.domain.*
import com.cookie.user.generated.internalapi.api.UserPlanningApi
import com.cookie.user.generated.internalapi.model.*
import com.cookie.user.persistence.PlanningContextRepository
import com.cookie.user.security.IdentityTokens
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import org.springframework.web.bind.annotation.ModelAttribute
import org.springframework.web.method.HandlerMethod
import org.springframework.web.servlet.HandlerMapping
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.nio.file.Path
import java.time.Clock

@Controller
class UserPlanningController(
    private val request: HttpServletRequest, private val repository: PlanningContextRepository,
    private val tokens: IdentityTokens, private val mapper: ObjectMapper, properties: UserProperties, clock: Clock,
) : UserPlanningApi {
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
        WorkloadTokenVerifier(URI.create(it), "user", Path.of(properties.workloadJwksPath), clock)
    }
    private val grants = properties.planningIssuer.takeIf { it.isNotBlank() }?.let {
        PlanningGrantVerifier(URI.create(it), "user", Path.of(properties.planningJwksPath), clock)
    }

    private fun denied(): Nothing = throw UserFailure("PLANNING_DENIED", 403)
    private fun unavailable(): Nothing = throw UserFailure("AUTHENTICATION_UNAVAILABLE", 503)

    @ModelAttribute
    fun authenticateInternalRequest() {
        val auth = request.getHeaders("Authorization").toList().singleOrNull()
        if (auth == null || !auth.startsWith("Bearer ")) throw UserFailure("INVALID_WORKLOAD", 401)
        val caller = try {
            (workload ?: unavailable()).authenticate(auth.drop(7))
        } catch (_: InvalidWorkloadToken) {
            throw UserFailure("INVALID_WORKLOAD", 401)
        } catch (_: WorkloadKeysUnavailable) { unavailable() }
        val method = (request.getAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE) as HandlerMethod).method.name
        val expected = when (method) {
            "getHealthProfile" -> "health"
            "getCookingRestrictions" -> "recipe"
            "getUserPlanningContext", "getScheduledUserPlanningContext", "getPlanningCalendarContext" -> "meal_planner"
            else -> denied()
        }
        if (caller.subject != expected) denied()
        val scheduled = method == "getScheduledUserPlanningContext" || method == "getPlanningCalendarContext"
        val delegated = request.getHeaders("X-Cookie-User-Token").toList()
        val background = request.getHeaders("X-Cookie-Planning-Grant").toList()
        if (method == "getHealthProfile") {
            if (delegated.isNotEmpty() || background.isNotEmpty()) denied()
        } else if (scheduled) {
            if (delegated.isNotEmpty() || background.singleOrNull().isNullOrBlank()) denied()
        } else if (background.isNotEmpty() || delegated.singleOrNull().isNullOrBlank()) denied()
        verifyTrustDomains(scheduled)
        request.setAttribute("user.workload", caller)
    }

    private fun verifyTrustDomains(scheduled: Boolean) {
        try {
            val identity = tokens.trustedKeys().map { it.w }.toSet()
            val workers = (workload ?: unavailable()).trustedKeys().map { it.w }.toSet()
            if (identity.isEmpty() || identity.intersect(workers).isNotEmpty()) unavailable()
            if (scheduled && (grants ?: unavailable()).trustedKeys().any { it.w in identity || it.w in workers })
                unavailable()
        } catch (_: WorkloadKeysUnavailable) { unavailable() }
          catch (_: GrantKeysUnavailable) { unavailable() }
    }

    private val limit get() = (request.getAttribute("user.workload") as WorkloadTokenVerifier.Principal).validUntil
    private fun delegated(jwt: String) = try {
        tokens.authenticate(jwt)
    } catch (e: UserFailure) {
        if (e.status == 401) denied()
        throw e
    }

    private fun verify(check: (PlanningGrantVerifier) -> PlanningGrant) = try {
        check(grants ?: unavailable())
    } catch (_: InvalidGrant) { denied() }
      catch (_: GrantKeysUnavailable) { unavailable() }

    private inline fun <reified T : Any> response(value: Any): ResponseEntity<T> =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(mapper.convertValue(value, T::class.java))

    override fun getHealthProfile(healthProfileQuery: HealthProfileQuery, traceparent: String?): ResponseEntity<HealthProfile> =
        response(repository.healthProfile(healthProfileQuery.accountId, healthProfileQuery.includeHistory == true, limit,
            healthProfileQuery.afterRevision ?: 0L))

    override fun getCookingRestrictions(xCookieUserToken: String, traceparent: String?): ResponseEntity<CookingRestrictions> {
        val user = delegated(xCookieUserToken)
        return response(repository.restrictions(user.accountId, minOf(limit, user.validUntil)))
    }

    override fun getUserPlanningContext(xCookieUserToken: String, planningWindow: PlanningWindow,
                                        traceparent: String?): ResponseEntity<PlanningContext> {
        val user = delegated(xCookieUserToken)
        if (user.accountId != planningWindow.accountId) denied()
        ensure(planningWindow.weekEnd == planningWindow.weekStart.plusDays(6))
        return response(repository.week(user.accountId, planningWindow.weekStart, minOf(limit, user.validUntil)))
    }

    override fun getPlanningCalendarContext(xCookiePlanningGrant: String, planningActivation: PlanningActivation,
                                           traceparent: String?): ResponseEntity<PlanningCalendar> {
        val grant = verify { it.verify(xCookiePlanningGrant, "user.planning.calendar", planningActivation.accountId,
            period = planningActivation.subscriptionPeriodId) }
        return response(repository.calendar(grant.accountId, minOf(limit, grant.validUntil)))
    }

    override fun getScheduledUserPlanningContext(xCookiePlanningGrant: String, scheduledPlanningWindow: ScheduledPlanningWindow,
                                                  traceparent: String?): ResponseEntity<PlanningContext> {
        val task = with(scheduledPlanningWindow) {
            Assignment(accountId, jobId, cycleId, weekStart, weekEnd)
        }
        val grant = verify { it.verify(xCookiePlanningGrant, "user.planning.scheduled", task.accountId, task) }
        return response(repository.week(grant.accountId, task.weekStart, minOf(limit, grant.validUntil)))
    }
}
