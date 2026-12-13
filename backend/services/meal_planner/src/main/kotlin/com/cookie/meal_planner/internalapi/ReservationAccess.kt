package com.cookie.meal_planner.internalapi

import com.cookie.meal_planner.MealPlannerFailure
import com.cookie.meal_planner.config.MealPlannerProperties
import com.cookie.meal_planner.persistence.MealPlannerDatabase
import com.cookie.meal_planner.security.IdentityTokens
import com.cookie.platform.web.security.*
import jakarta.servlet.http.HttpServletRequest
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import java.net.URI
import java.nio.file.Path
import java.time.*
import java.util.UUID

@Component
@ConditionalOnProperty(name=["cookie.meal-planner.mode"],havingValue="api",matchIfMissing=true)
class ReservationAccess(
    private val request: HttpServletRequest,private val identity: IdentityTokens,private val db: MealPlannerDatabase,
    settings: MealPlannerProperties,private val clock: Clock,
) {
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

    fun <T:Any> run(caller: String,account: UUID,token: String?=null,action: ()->T): T {
        val auth=request.getHeaders("Authorization").toList().singleOrNull() ?: invalid()
        if (!auth.startsWith("Bearer ")) invalid()
        val principal=try {
            val trust=verifier ?: unavailable()
            val worker=trust.authenticate(auth.drop(7))
            if (worker.subject!=caller) denied()
            if (token!=null && trust.trustedKeys().map { it.w }.intersect(identity.trustedKeys().map { it.w }.toSet()).isNotEmpty())
                unavailable()
            worker
        } catch (_: InvalidWorkloadToken) { invalid() }
          catch (_: WorkloadKeysUnavailable) { unavailable() }
        val users=request.getHeaders("X-Cookie-User-Token").toList()
        if (users!=listOfNotNull(token) || request.getHeaders("X-Cookie-Planning-Grant").hasMoreElements()) denied()
        val user=token?.let { identity.authenticate(it) }
        if (user!=null && user.accountId!=account) denied()
        if (!ready()) unavailable()
        return db.forAccount(account,true) {
            val now=clock.instant()
            if(now>=principal.validUntil || (user!=null && now>=user.validUntil)) invalid()
            action()
        }
    }
}
