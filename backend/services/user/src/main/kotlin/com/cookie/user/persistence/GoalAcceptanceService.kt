package com.cookie.user.persistence

import com.cookie.contracts.assessment.AssessmentWire
import com.cookie.user.domain.UserFailure
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.util.UUID

/** Replay-only compatibility for committed User commands. No new signed input can mutate a profile. */
@Component
class GoalAcceptanceService(private val store: JdbcUserStore) {
    fun accept(
        account: UUID, key: UUID, purpose: String, receipt: String, input: JsonNode, until: Instant? = null,
    ): JsonNode {
        // Keep the command fingerprint stable across the upgrade. A retry of a
        // committed request succeeds even if the original receipt has expired.
        val command = listOf(receipt, AssessmentWire.hash(store.mapper, input))
        val response = store.command(account, key, "assessment:$purpose", command, JsonNode::class.java, until) {
            throw UserFailure("GOAL_MOVED_TO_HEALTH", 409)
        }
        if (response.has("error")) throw UserFailure("NEEDS_NEW_PREVIEW", 409)
        return response
    }
}
