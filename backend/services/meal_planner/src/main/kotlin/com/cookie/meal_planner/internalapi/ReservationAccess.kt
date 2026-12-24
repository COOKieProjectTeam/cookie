package com.cookie.meal_planner.internalapi

import com.cookie.meal_planner.MealPlannerFailure
import com.cookie.meal_planner.config.MealPlannerProperties
import com.cookie.meal_planner.persistence.MealPlannerDatabase
import com.cookie.meal_planner.security.IdentityTokens
import com.cookie.platform.web.security.*
import jakarta.servlet.http.HttpServletRequest
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.web.bind.annotation.ControllerAdvice
import org.springframework.web.bind.annotation.ModelAttribute
import org.springframework.web.method.HandlerMethod
import org.springframework.web.servlet.HandlerMapping
import java.net.URI
import java.nio.file.Path
import java.time.*
import java.util.UUID

@ControllerAdvice(assignableTypes=[CookingReservationsController::class,DiaryReservationsController::class])
@ConditionalOnProperty(name=["cookie.meal-planner.mode"],havingValue="api",matchIfMissing=true)
class ReservationAccess(
    private val request: HttpServletRequest,private val identity: IdentityTokens,private val db: MealPlannerDatabase,
    settings: MealPlannerProperties,private val clock: Clock,environment: org.springframework.core.env.Environment,
) {
    private val local = environment.activeProfiles.isNotEmpty() &&
        environment.activeProfiles.all { it in setOf("dev","test") }
    private val verifier=settings.workloadIssuer.takeIf { it.isNotBlank() }?.let {
        require(it!=settings.issuer && it!=settings.planningIssuer && settings.workloadJwksPath.isNotEmpty())
        WorkloadTokenVerifier(URI.create(it),"meal_planner",Path.of(settings.workloadJwksPath),clock)
    }
    private fun invalid(): Nothing=throw MealPlannerFailure("INVALID_WORKLOAD",401)
    private fun denied(): Nothing=throw MealPlannerFailure("FORBIDDEN",403)
    private fun unavailable(): Nothing=throw MealPlannerFailure("WORKLOAD_UNAVAILABLE",503)
    private val grant=settings.planningIssuer.takeIf { it.isNotBlank() }?.let {
        com.cookie.contracts.planning.PlanningGrantVerifier(URI.create(it),"meal_planner",Path.of(settings.planningJwksPath),clock)
    }
    fun ready()=runCatching {
        val workers=verifier?.trustedKeys()?.map { it.w }?.toSet().orEmpty()
        val users=identity.trustedKeys().map { it.w }.toSet()
        val grants=grant?.trustedKeys()?.map { it.w }.orEmpty()
        workers.isNotEmpty() && users.isNotEmpty() && workers.intersect(users).isEmpty() &&
            grants.none { it in workers || it in users }
    }.getOrDefault(false)

    private data class Authority(val worker: WorkloadTokenVerifier.Principal, val user: IdentityAccessTokenVerifier.Principal?)

    @ModelAttribute
    fun authenticateInternalRequest() {
        val operation=(request.getAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE) as HandlerMethod).method.name
        val caller=when(operation) {
            "reservePlannedCook","settlePlannedCook","updatePlannedCookSession" -> "recipe"
            "reserveDiaryAssignment","settleDiaryAssignment","updateDiaryFactLink" -> "nutrition"
            else -> denied()
        }
        val auth=request.getHeaders("Authorization").toList().singleOrNull() ?: invalid()
        if (!auth.startsWith("Bearer ")) invalid()
        val principal=try {
            val trust=verifier ?: unavailable()
            val worker=trust.authenticate(auth.drop(7))
            if (worker.subject!=caller) denied()
            worker
        } catch (_: InvalidWorkloadToken) { invalid() }
          catch (_: WorkloadKeysUnavailable) { unavailable() }
        val users=request.getHeaders("X-Cookie-User-Token").toList()
        if (request.getHeaders("X-Cookie-Planning-Grant").hasMoreElements()) denied()
        val delegated=operation=="reservePlannedCook" || operation=="reserveDiaryAssignment"
        if (delegated && users.singleOrNull().isNullOrBlank() || !delegated && users.isNotEmpty()) denied()
        if (!ready()) unavailable()
        val user=try {
            users.singleOrNull()?.let(identity::authenticate)
        } catch (failure: MealPlannerFailure) {
            if (failure.status==401) denied()
            throw failure
        }
        request.setAttribute("planner.authority", Authority(principal,user))
    }

    fun <T:Any> run(account: UUID,action: ()->T): T {
        val (principal,user)=request.getAttribute("planner.authority") as? Authority ?: invalid()
        if (user!=null && user.accountId!=account) denied()
        if (user!=null && !local) throw MealPlannerFailure("ENTITLEMENT_UNAVAILABLE",503)
        return db.forAccount(account,true) {
            val now=clock.instant()
            if(now>=principal.validUntil) invalid()
            if(user!=null && now>=user.validUntil) denied()
            action()
        }
    }
}
