package com.cookie.recipe.internalapi

import com.cookie.contracts.planning.*
import com.cookie.platform.web.security.*
import com.cookie.recipe.config.RecipeProperties
import com.cookie.recipe.RecipeFailure
import com.cookie.recipe.persistence.Catalog
import com.cookie.recipe.persistence.RecipeDatabase
import com.cookie.recipe.generated.internalapi.api.RecipePlanningApi
import com.cookie.recipe.generated.internalapi.model.*
import com.cookie.recipe.persistence.RecipePlanningQueries
import com.cookie.recipe.security.IdentityTokens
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
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name=["cookie.recipe.mode"], havingValue="api", matchIfMissing=true)
class RecipePlanningController(
    private val request: HttpServletRequest, private val repository: RecipePlanningQueries,
    private val catalog: Catalog, private val db: RecipeDatabase,
    private val tokens: IdentityTokens, private val mapper: ObjectMapper, properties: RecipeProperties, private val clock: Clock,
) : RecipePlanningApi {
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
        WorkloadTokenVerifier(URI.create(it), "recipe", Path.of(properties.workloadJwksPath), clock)
    }
    private val grants = properties.planningIssuer.takeIf { it.isNotBlank() }?.let {
        PlanningGrantVerifier(URI.create(it), "recipe", Path.of(properties.planningJwksPath), clock)
    }

    private fun denied(): Nothing = throw RecipeFailure("PLANNING_DENIED", 403)
    private fun unavailable(): Nothing = throw RecipeFailure("AUTHENTICATION_UNAVAILABLE", 503)

    @ModelAttribute
    fun authenticateInternalRequest() {
        val auth = request.getHeaders("Authorization").toList().singleOrNull()
        if (auth == null || !auth.startsWith("Bearer ")) throw RecipeFailure("INVALID_WORKLOAD", 401)
        val caller = try {
            (workload ?: unavailable()).authenticate(auth.drop(7))
        } catch (_: InvalidWorkloadToken) {
            throw RecipeFailure("INVALID_WORKLOAD", 401)
        } catch (_: WorkloadKeysUnavailable) { unavailable() }
        val method = (request.getAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE) as HandlerMethod).method.name
        if (caller.subject != "meal_planner") denied()
        val scheduled = when (method) {
            "listScheduledRecipeCandidates", "resolveScheduledRecipeBatch" -> true
            "listRecipePlanningCandidates", "resolveRecipePlanningBatch", "checkRecipePlanningPins" -> false
            else -> denied()
        }
        val delegated = request.getHeaders("X-Cookie-User-Token").toList()
        val background = request.getHeaders("X-Cookie-Planning-Grant").toList()
        if (scheduled) {
            if (delegated.isNotEmpty() || background.singleOrNull().isNullOrBlank()) denied()
        } else if (background.isNotEmpty() || delegated.singleOrNull().isNullOrBlank()) denied()
        verifyTrustDomains(scheduled)
        request.setAttribute("recipe.workload", caller)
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

    private val limit get() = (request.getAttribute("recipe.workload") as WorkloadTokenVerifier.Principal).validUntil
    private fun delegated(jwt: String) = try {
        tokens.authenticate(jwt)
    } catch (e: RecipeFailure) {
        if (e.status == 401) denied()
        throw e
    }

    private fun verify(check: (PlanningGrantVerifier) -> PlanningGrant) = try {
        check(grants ?: unavailable())
    } catch (_: InvalidGrant) { denied() }
      catch (_: GrantKeysUnavailable) { unavailable() }

    private inline fun <reified T : Any> execute(
        scope: RecipePlanningScope, token: String, scheduled: Boolean, permission: String, maxBytes: Int,
        crossinline action: () -> Any,
    ): ResponseEntity<T> {
        val task = with(scope) { Assignment(accountId, jobId, cycleId, weekStart, weekEnd) }
        val account = task.accountId
        val expires = if (scheduled) {
            val grant = verify { it.verify(token, permission, account, task) }
            if (grant.revision != scope.entitlementRevision) denied()
            grant.validUntil
        } else {
            val caller = delegated(token)
            if (caller.accountId != account || scope.entitlementRevision <= 0) denied()
            caller.validUntil
        }
        val rights = if (scheduled) null else catalog.rights(account)
        val until = minOf(expires, limit)
        return db.forAccount(account) {
            db.jdbc.execute("SELECT pg_advisory_xact_lock_shared(91,3)")
            if (!db.deliverySafe()) throw RecipeFailure("RECONCILIATION_REQUIRED",503)
            db.lockCatalog()
            if (clock.instant() >= until || rights?.invoke() == false) denied()
            val dto = mapper.convertValue(action(), T::class.java)
            if (mapper.writeValueAsBytes(dto).size > maxBytes) throw RecipeFailure("SNAPSHOT_TOO_LARGE",500)
            ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(dto)
        }
    }

    override fun listRecipePlanningCandidates(xCookieUserToken: String, recipeCandidateQuery: RecipeCandidateQuery,
                                               traceparent: String?) =
        execute<RecipeCandidatePage>(recipeCandidateQuery.scope, xCookieUserToken, false, "recipe.planning.candidates",
            524288) { repository.candidates(recipeCandidateQuery, false) }

    override fun listScheduledRecipeCandidates(xCookiePlanningGrant: String, recipeCandidateQuery: RecipeCandidateQuery,
                                               traceparent: String?) =
        execute<RecipeCandidatePage>(recipeCandidateQuery.scope, xCookiePlanningGrant, true, "recipe.planning.candidates",
            524288) { repository.candidates(recipeCandidateQuery, true) }

    override fun checkRecipePlanningPins(xCookieUserToken: String, recipePinQuery: RecipePinQuery,
                                         traceparent: String?) =
        execute<RecipePinResult>(recipePinQuery.scope, xCookieUserToken, false, "recipe.planning.pins",
            524288) { repository.pins(recipePinQuery) }

    override fun resolveRecipePlanningBatch(xCookieUserToken: String, recipeBatchQuery: RecipeBatchQuery,
                                            traceparent: String?) =
        execute<RecipeBatchResult>(recipeBatchQuery.scope, xCookieUserToken, false, "recipe.planning.resolve",
            1048576) { repository.resolve(recipeBatchQuery, false) }

    override fun resolveScheduledRecipeBatch(xCookiePlanningGrant: String, recipeBatchQuery: RecipeBatchQuery,
                                             traceparent: String?) =
        execute<RecipeBatchResult>(recipeBatchQuery.scope, xCookiePlanningGrant, true, "recipe.planning.resolve",
            1048576) { repository.resolve(recipeBatchQuery, true) }
}
