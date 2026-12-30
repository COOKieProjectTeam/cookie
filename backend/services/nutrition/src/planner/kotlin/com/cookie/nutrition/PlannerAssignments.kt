package com.cookie.nutrition

import com.cookie.meal_planner.client.MealPlannerClient
import com.cookie.meal_planner.client.PlannerRemoteFailure
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import java.net.URI
import java.util.UUID

@Component
class PlannerAssignments(private val mapper: ObjectMapper, private val config: DiarySettings,
                         private val providers: DiaryProviders, env: Environment) : AssignmentReader {
    private val client = config.plannerOrigin.takeIf(String::isNotBlank)?.let {
        require(config.plannerTokenPath.isNotBlank())
        MealPlannerClient(URI.create(it), env.activeProfiles.isNotEmpty() && env.activeProfiles.all { it in setOf("dev","test") })
    }

    override fun read(user: UUID, item: UUID, token: String, trace: String?): ObjectNode = try {
        val assignment = checkNotNull(client).getDiaryAssignment(item,user,
            providers.workload(config.plannerTokenPath),token,trace)
        mapper.valueToTree(assignment)
    } catch (e: PlannerRemoteFailure) {
        when (e.status) {
            400 -> invalid()
            403, 404 -> missing()
            409 -> conflict()
            else -> unavailable()
        }
    } catch (e: Exception) {
        if (e is InterruptedException) Thread.currentThread().interrupt()
        unavailable()
    }
}
