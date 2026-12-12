package com.cookie.food_catalog.api

import com.cookie.food_catalog.generated.runtime.api.SystemApi
import com.cookie.food_catalog.generated.runtime.model.ProbeStatus
import com.cookie.food_catalog.infrastructure.messaging.AccountDeletionConsumer
import com.cookie.food_catalog.security.AccountAccess
import com.cookie.food_catalog.security.IdentityTokens
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RestController

@RestController
class RuntimeController(private val db: AccountAccess, private val tokens: IdentityTokens,
    private val consumer: AccountDeletionConsumer,
    private val budget: com.cookie.food_catalog.infrastructure.off.OffRequestBudget) : SystemApi {
    override fun getLiveness() = ResponseEntity.ok(ProbeStatus(ProbeStatus.Status.ok))
    override fun getReadiness() = if (consumer.ready() && tokens.ready() && db.ready() && budget.ready()) getLiveness()
        else ResponseEntity.status(503).body(ProbeStatus(ProbeStatus.Status.not_ready))
}
