package com.cookie.recipe.internalapi

import com.cookie.platform.web.security.*
import com.cookie.recipe.*
import com.cookie.recipe.config.RecipeProperties
import com.cookie.recipe.domain.Composition
import com.cookie.recipe.domain.Selection
import com.cookie.recipe.generated.internalapi.api.RecipeInternalApi
import com.cookie.recipe.generated.internalapi.model.RecipeResolveInput
import com.cookie.recipe.generated.internalapi.model.RecipeSnapshot
import com.cookie.recipe.persistence.Catalog
import com.cookie.recipe.persistence.Cooking
import com.cookie.recipe.persistence.RecipeDatabase
import com.cookie.recipe.security.IdentityTokens
import jakarta.servlet.http.HttpServletRequest
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import java.net.URI
import java.nio.file.Path
import java.time.Clock
import java.util.UUID

@Controller
@ConditionalOnProperty(name=["cookie.recipe.mode"],havingValue="api",matchIfMissing=true)
class RecipeInternalController(
    private val request: HttpServletRequest, private val tokens: IdentityTokens,
    private val db: RecipeDatabase, private val catalog: Catalog, private val cooking: Cooking,
    properties: RecipeProperties, private val clock: Clock,
) : RecipeInternalApi {
    init { require(properties.workloadIssuer.isBlank()==properties.workloadJwksPath.isBlank()) }
    private val verifier = properties.workloadIssuer.takeIf { it.isNotBlank() }?.let {
        WorkloadTokenVerifier(URI.create(it),"recipe",Path.of(properties.workloadJwksPath),clock)
    }

    private data class Delegation(val user: UUID, val workloadUntil: java.time.Instant, val userUntil: java.time.Instant)
    private fun authenticate(): Delegation {
        val auth = request.getHeaders("Authorization").toList().singleOrNull()
        if (auth==null || !auth.startsWith("Bearer ")) throw RecipeFailure("INVALID_WORKLOAD",401)
        val caller = try {
            (verifier ?: throw RecipeFailure("WORKLOAD_UNAVAILABLE",503)).authenticate(auth.drop(7))
        } catch (_: InvalidWorkloadToken) {
            throw RecipeFailure("INVALID_WORKLOAD",401)
        } catch (_: WorkloadKeysUnavailable) {
            throw RecipeFailure("WORKLOAD_UNAVAILABLE",503)
        }
        val delegated = request.getHeader("X-Cookie-User-Token")
        if (caller.subject!="nutrition" || request.getHeader("X-Cookie-Planning-Grant") != null || delegated.isNullOrBlank() ||
            request.getHeaders("X-Cookie-User-Token").toList().size!=1) throw RecipeFailure("RESOLVE_DENIED",403)
        return try {
            val identity=tokens.authenticate(delegated)
            Delegation(identity.accountId,caller.validUntil,identity.validUntil)
        } catch (e: RecipeFailure) {
            if (e.status==401) throw RecipeFailure("RESOLVE_DENIED",403)
            throw e
        }
    }

    // Authenticate before Spring binds the mandatory delegated header or deserializes a body.
    @org.springframework.web.bind.annotation.ModelAttribute
    fun authenticateInternalRequest() {
        request.setAttribute("recipe.delegated-user",authenticate())
    }

    override fun resolveRecipeForNutrition(xCookieUserToken: String, recipeResolveInput: RecipeResolveInput,
                                            traceparent: String?): ResponseEntity<RecipeSnapshot> {
        val delegation = request.getAttribute("recipe.delegated-user") as Delegation
        val user = delegation.user
        val mapper = catalog.mapper
        val sessionId = recipeResolveInput.cookingSessionId
        val choice = recipeResolveInput.selection
        require((sessionId==null) != (choice==null))
        val rights = if (sessionId==null) catalog.rights(user) else null
        return db.forAccount(user) {
            if (choice!=null) db.lockCatalog()
            val now = clock.instant()
            if (now >= delegation.workloadUntil) throw RecipeFailure("INVALID_WORKLOAD",401)
            if (now >= delegation.userUntil) throw RecipeFailure("RESOLVE_DENIED",403)
            val result = mutableMapOf<String,Any>()
            val composition = if (sessionId!=null) {
                val session = cooking.get(user,sessionId)
                if (session["status"]!="COMPLETED") throw RecipeFailure("SESSION_NOT_COMPLETED",409)
                result["sourceType"]="COOKING_SESSION"
                result["cookingSessionId"]=sessionId
                result["cookingSessionVersion"]=session["version"]!!
                session["plannedCookId"]?.let { result["plannedCookId"]=it }
                result["title"]=session["title"]!!
                val saved = mapper.convertValue(session["composition"],Composition::class.java)
                saved.copy(basisYield=(session["actualYield"] as? com.cookie.recipe.domain.Output) ?: saved.basisYield)
            } else {
                val selection = mapper.convertValue(choice,Selection::class.java)
                val card = catalog.current(selection.recipeId,selection.recipeVersion)
                result["sourceType"]="CATALOG"
                result["title"]=card.metadata.text("title")
                catalog.resolve(card,requireNotNull(rights)(),selection,null)
            }
            result["snapshotVersion"] = if (composition.portionPolicy == null) 1 else 2
            result.putAll(mapper.document(composition)-"steps")
            result["ingredientScale"]=mapOf("numerator" to composition.requestedServings,"denominator" to composition.baseServings)
            val dto = mapper.convertValue(result,RecipeSnapshot::class.java)
            if (mapper.writeValueAsBytes(dto).size>524288) throw RecipeFailure("SNAPSHOT_TOO_LARGE", 500)
            ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(dto)
        }
    }
}
