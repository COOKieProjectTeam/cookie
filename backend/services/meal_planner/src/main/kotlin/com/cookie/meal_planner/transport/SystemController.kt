package com.cookie.meal_planner.transport

import com.cookie.meal_planner.generated.runtime.api.SystemApi
import com.cookie.meal_planner.generated.runtime.model.ProbeStatus
import com.cookie.meal_planner.security.IdentityTokens
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import com.cookie.meal_planner.persistence.MealPlannerDatabase

@Controller
class SystemController(private val database:MealPlannerDatabase,private val tokens:IdentityTokens?,
    private val internalAccess:com.cookie.meal_planner.internalapi.ReservationAccess?):SystemApi {
    override fun getLiveness()=ResponseEntity.ok(ProbeStatus(ProbeStatus.Status.ok))
    override fun getReadiness():ResponseEntity<ProbeStatus> {
        val ready=runCatching { database.ready() && (tokens?.ready() ?: true) && (internalAccess?.ready() ?: true) }.getOrDefault(false)
        return ResponseEntity.status(if(ready) 200 else 503).body(ProbeStatus(if(ready) ProbeStatus.Status.ok else ProbeStatus.Status.not_ready))
    }
}
