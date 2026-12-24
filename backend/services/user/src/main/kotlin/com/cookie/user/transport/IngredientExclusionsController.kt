package com.cookie.user.transport

import com.cookie.user.domain.IngredientExclusionSnapshot
import com.cookie.user.domain.UserFailure
import com.cookie.user.domain.ensure
import com.cookie.user.generated.api.IngredientExclusionsApi
import com.cookie.user.generated.model.IngredientExclusions
import com.cookie.user.generated.model.IngredientExclusionsPatch
import com.cookie.user.persistence.PlanningContextRepository
import com.cookie.user.security.IdentityTokens
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import java.util.UUID

@Controller
class IngredientExclusionsController(
    private val request: HttpServletRequest, private val repository: PlanningContextRepository,
    private val tokens: IdentityTokens,
) : IngredientExclusionsApi {
    private fun account(): com.cookie.platform.web.security.IdentityAccessTokenVerifier.Principal {
        val auth = request.getHeaders("Authorization").toList().singleOrNull()
        if (auth == null || !auth.startsWith("Bearer ", true)) throw UserFailure("INVALID_ACCESS_TOKEN", 401)
        return tokens.authenticate(auth.drop(7))
    }

    private fun response(snapshot: IngredientExclusionSnapshot) = ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(IngredientExclusions(snapshot.planningRevision, snapshot.excludedIngredientIds.toSet()))

    override fun getIngredientExclusions() = account().let { response(repository.exclusions(it.accountId, it.validUntil)) }

    override fun updateIngredientExclusions(
        idempotencyKey: UUID, ingredientExclusionsPatch: IngredientExclusionsPatch,
    ): ResponseEntity<IngredientExclusions> {
        val user = account()
        ensure(idempotencyKey.toString().equals(request.getHeaders("Idempotency-Key").toList().singleOrNull(), true))
        return response(repository.replaceExclusions(user.accountId, idempotencyKey,
            ingredientExclusionsPatch.expectedRevision, ingredientExclusionsPatch.excludedIngredientIds, user.validUntil))
    }
}
