package com.cookie.user.transport

import com.cookie.user.domain.UserFailure
import com.cookie.user.domain.ensure
import com.cookie.user.generated.api.PlanningPreferencesApi
import com.cookie.user.generated.model.PlanningPreferences
import com.cookie.user.generated.model.PlanningPreferencesPatch
import com.cookie.user.persistence.PlanningContextRepository
import com.cookie.user.security.IdentityTokens
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.util.UUID

@Controller
class PlanningPreferencesController(
    private val request: HttpServletRequest, private val repository: PlanningContextRepository,
    private val tokens: IdentityTokens, private val mapper: ObjectMapper,
) : PlanningPreferencesApi {
    private fun account(): com.cookie.platform.web.security.IdentityAccessTokenVerifier.Principal {
        val auth = request.getHeaders("Authorization").toList().singleOrNull()
        if (auth == null || !auth.startsWith("Bearer ", true)) throw UserFailure("INVALID_ACCESS_TOKEN", 401)
        return tokens.authenticate(auth.drop(7))
    }

    private fun response(value: com.cookie.user.domain.PlanningPreferences) =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(mapper.convertValue(value, PlanningPreferences::class.java))

    override fun getPlanningPreferences() = account().let { response(repository.preferences(it.accountId, it.validUntil)) }

    override fun updatePlanningPreferences(idempotencyKey: UUID, planningPreferencesPatch: PlanningPreferencesPatch): ResponseEntity<PlanningPreferences> {
        val user = account()
        ensure(idempotencyKey.toString().equals(request.getHeaders("Idempotency-Key").toList().singleOrNull(), true))
        val patch = request.getAttribute("user.preferences.patch") as JsonNode
        ensure(planningPreferencesPatch.expectedRevision > 0)
        return response(repository.patch(user.accountId, idempotencyKey, patch, user.validUntil))
    }
}
