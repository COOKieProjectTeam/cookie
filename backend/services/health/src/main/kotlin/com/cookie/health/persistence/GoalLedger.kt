package com.cookie.health.persistence

import com.cookie.health.domain.AssessmentInputs
import com.cookie.user.client.generated.model.HealthProfile
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.util.UUID

internal val JsonNode.revision get() = path("revision").longValue()
internal val JsonNode.effective get() = LocalDate.parse(path("effectiveFrom").asString())
internal val JsonNode.outcome get() = path("outcome").asString()
internal fun List<JsonNode>.applicable(date: LocalDate) = lastOrNull { it.effective <= date }

/** A transaction-local view, always constructed under the Health account lock. */
internal class GoalLedger(
    private val user: UUID,
    private val store: HealthMeasurements,
    profiles: HealthProfiles,
    writable: Boolean,
) {
    private val jdbc = store.jdbc
    private val mapper = store.mapper
    val goals = mutableListOf<JsonNode>()
    val waters = mutableListOf<JsonNode>()
    val revision get() = goals.lastOrNull()?.revision ?: 0L
    val hasAcceptedGoal get() = goals.any { it.outcome == "CALCULATED" || it.outcome == "NO_CALORIE_GOAL" }
    val waterRevision get() = waters.lastOrNull()?.revision ?: 0L
    val measurementVersion: Long
    val profile: HealthProfile
    val bases = mutableMapOf<Long, AssessmentInputs>()
    private var legacyWaterRevision = 0L
    fun hydration(day: LocalDate): JsonNode? {
        val applicable = waters.filter { it.effective <= day }
        return applicable.lastOrNull { it.revision > legacyWaterRevision }
            ?: applicable.maxWithOrNull(compareBy({ it.effective }, { it.revision }))
    }

    private var sequence = 0L

    init {
        val status = jdbc.query("SELECT measurement_version,imported FROM goal_reviews WHERE user_id=?",
            { row, _ -> row.getLong(1) to row.getBoolean(2) }, user).singleOrNull()
        measurementVersion = status?.first ?: 0L
        val migrate = status?.second != true
        profile = profiles.read(user, migrate)
        if (migrate) {
            // Frozen rows retain their original revision, date, profile label and target kinds.
            goals += profile.legacyGoals.map(mapper::readTree)
            waters += profile.legacyHydration.map(mapper::readTree)
            legacyWaterRevision = waterRevision
            if (writable) {
                goals.forEach { append("nutrition", it, null, null) }
                waters.forEach { append("water", it, null, null) }
                jdbc.update("""INSERT INTO goal_reviews(user_id,imported) VALUES (?,true)
                    ON CONFLICT (user_id) DO UPDATE SET imported=true""", user)
            }
        } else {
            jdbc.query("""SELECT kind,document,command_seq,assessment FROM goal_versions
                WHERE user_id=? ORDER BY revision""", { row ->
                val value = mapper.readTree(row.getString("document"))
                if (row.getString("kind") == "nutrition") {
                    goals.add(value)
                    row.getString("assessment")?.let { bases[value.revision] = mapper.readValue(it, AssessmentInputs::class.java) }
                } else {
                    waters.add(value)
                    if (row.getObject("command_seq") == null) legacyWaterRevision = value.revision
                }
                sequence = maxOf(sequence, row.getLong("command_seq"))
            }, user)
        }
    }

    private fun append(kind: String, document: JsonNode, seq: Long?, inputs: AssessmentInputs?) {
        jdbc.update("""INSERT INTO goal_versions(user_id,kind,revision,command_seq,effective_from,document,assessment)
            VALUES (?,?,?,?,?,?::jsonb,?::jsonb)""", user, kind, document.revision, seq, document.effective,
            document.toString(), inputs?.let(mapper::writeValueAsString))
    }

    fun record(goal: JsonNode? = null, inputs: AssessmentInputs? = null, water: JsonNode? = null) {
        require(goal != null || water != null)
        sequence++
        val payload = mutableMapOf<String, Any>("userId" to user)
        if (goal != null) {
            check(goal.revision == revision + 1)
            append("nutrition", goal, sequence, inputs)
            goals.add(goal)
            if (inputs != null) bases[goal.revision] = inputs
            payload["nutritionGoalVersion"] = goal
        }
        if (water != null) {
            check(water.revision == waterRevision + 1)
            append("water", water, sequence, null)
            waters.add(water)
            payload["hydrationGoalVersion"] = water
        }
        store.event(user, "health.goal.changed", 1, "health_goal", user.toString(), sequence, payload)
    }

    fun water(target: Int?, date: LocalDate) = store.json(mapOf(
        "id" to UUID.randomUUID(), "revision" to waterRevision + 1, "effectiveFrom" to date,
        "source" to "MANUAL", "targetMl" to target,
    ))
}
