package com.cookie.recipe.transport

import com.cookie.recipe.generated.runtime.api.SystemApi
import com.cookie.recipe.generated.runtime.model.ProbeStatus
import com.cookie.recipe.security.IdentityTokens
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import com.cookie.recipe.persistence.RecipeDatabase

@Controller
class SystemController(private val database:RecipeDatabase,private val tokens:IdentityTokens?):SystemApi {
    override fun getLiveness()=ResponseEntity.ok(ProbeStatus(ProbeStatus.Status.ok))
    override fun getReadiness():ResponseEntity<ProbeStatus> {
        val ready=runCatching { if (tokens != null) database.ready() && tokens.ready() else database.ready(operator=true) && database.jdbc.queryForObject("SELECT EXISTS(SELECT FROM operator_principals WHERE enabled)", Boolean::class.java) == true }.getOrDefault(false)
        return ResponseEntity.status(if(ready) 200 else 503).body(ProbeStatus(if(ready) ProbeStatus.Status.ok else ProbeStatus.Status.not_ready))
    }
}
