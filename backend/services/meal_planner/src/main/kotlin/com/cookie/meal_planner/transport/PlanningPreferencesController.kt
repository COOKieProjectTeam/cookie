package com.cookie.meal_planner.transport

import com.cookie.meal_planner.generated.api.PlanningPreferencesApi
import com.cookie.meal_planner.generated.model.PlanningPreferences
import com.cookie.meal_planner.generated.model.PlanningPreferencesPatch
import com.cookie.meal_planner.persistence.PlannerCommands
import com.cookie.meal_planner.persistence.PlannerPreferences
import com.cookie.meal_planner.security.PlanningAccess
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import java.util.UUID

@Controller
@ConditionalOnProperty(name=["cookie.meal-planner.mode"],havingValue="api",matchIfMissing=true)
internal class PlanningPreferencesController(
    private val access: PlanningAccess, private val commands: PlannerCommands, private val preferences: PlannerPreferences,
) : PlanningPreferencesApi {
    private fun respond(value: PlanningPreferences) = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value)

    override fun getPlanningPreferences() = access.authenticate().let { a ->
        respond(access.transact(a) { preferences.read(a.account) })
    }

    override fun updatePlanningPreferences(idempotencyKey: UUID,planningPreferencesPatch: PlanningPreferencesPatch) =
        access.authenticate().let { a ->
            val cmd=commands.intent(a.account,idempotencyKey,"preferences",planningPreferencesPatch)
            respond(access.transact(a,true) {
                commands.replay(cmd,PlanningPreferences::class.java)
                    ?: commands.save(cmd,preferences.patch(a.account,planningPreferencesPatch))
            })
        }
}
