package com.cookie.progress

import com.cookie.contracts.calendar.CalendarPolicy
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.time.Instant

internal fun JsonNode.effectiveOverride(commit: () -> Instant): JsonNode {
    if (!has("override") || !has("validBefore")) return this
    if (CalendarPolicy.applies(commit(), instant("validBefore"))) return this
    return (deepCopy() as ObjectNode).also { it.set("override", path("previousOverride")) }
}
