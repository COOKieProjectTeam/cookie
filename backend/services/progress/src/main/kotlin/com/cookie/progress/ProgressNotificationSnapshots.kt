package com.cookie.progress

import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.util.UUID

internal class ProgressNotificationSnapshots(private val store: ProgressStore, private val mapper: ObjectMapper) {
    /** The calendar owns the transaction and holds the exclusive account lock. */
    fun emit(user: UUID, day: CalendarDay, userThrough: Long) {
        val date = day.date.toString()
        val zone = day.zone.id
        val food = store.latest(user, "nutrition.day.changed", date)?.payload
        val water = store.latest(user, "nutrition.water.changed", date)?.payload
        val goal = day.goalSequence?.let { seq ->
            store.jdbc.query("SELECT * FROM source_facts WHERE user_id=? AND owner='user' AND source_seq=?",
                store.factRow, user, seq).singleOrNull()?.let(::GoalRevision)
        }
        val hydration = store.history(user, "user.hydration_goal.changed", userThrough).map { it.first }.hydrationTarget(day.date)
        val override = store.latest(user, "user.goal_override.changed", date)?.payload
        // Notification v2 only represents genuine calorie ranges. References,
        // suspended goals and point values never become artificial intervals.
        val calories = goal?.nutrition?.takeIf { it.gradable }?.calories
            ?.takeIf { it.kind == com.cookie.progress.domain.GoalKind.RANGE }
        val pending = store.cursor(user, "user") < store.highEvidence(user, "user") || pendingIntake(user, date)
        val caloriesKnown = !pending && food != null && food.bool("hasFoodEntries") && food.belongsTo(zone)
        val waterKnown = !pending && water != null && water.belongsTo(zone)
        val payload = mapper.valueToTree<JsonNode>(mapOf(
            "userId" to user, "localDate" to date, "timezone" to zone,
            "calories" to mapOf(
                "consumed" to if (caloriesKnown) food.path("nutritionTotals").quantity("calories") else null,
                "goalState" to if (calories == null) "NO_CALORIE_GOAL" else "RANGE",
                "goalId" to goal?.payload?.string("id"), "goalRevision" to goal?.version,
                "low" to calories?.low, "high" to calories?.high,
                "cheatDay" to (override?.path("override")?.asString("") == "CHEAT_DAY"),
            ),
            "water" to buildMap<String, Any?> {
                put("consumedMl", if (waterKnown) water.count("totalMl") else null)
                put("targetMl", hydration)
                if (waterKnown && hydration != null) {
                    water.reminderSuppressionFrom(hydration)?.let { put("reminderSuppressionFrom", it) }
                }
            },
        ))
        val version = store.jdbc.query(
            """INSERT INTO notification_versions(user_id,local_date,zone_id,version,payload) VALUES (?,?,?,1,?::jsonb)
               ON CONFLICT(user_id,local_date,zone_id) DO UPDATE SET version=notification_versions.version+1,payload=EXCLUDED.payload
               WHERE notification_versions.payload IS DISTINCT FROM EXCLUDED.payload RETURNING version""",
            { row, _ -> row.getLong(1) }, user, day.date, zone, payload.toString(),
        ).singleOrNull() ?: return
        store.enqueue(user, "progress.day.updated", 2, "progress_day", "$user:$date:$zone", payload, version)
    }

    private fun pendingIntake(user: UUID, date: String): Boolean {
        val cursor = store.cursor(user, "nutrition")
        if (store.highEvidence(user, "nutrition") <= cursor) return false
        // A commit marker by itself carries no date. Keep the last complete
        // snapshots until a change to this date is known. A pending move
        // touching today suppresses intake until both halves are available.
        return store.jdbc.queryForObject("""SELECT EXISTS(SELECT 1 FROM source_facts
            WHERE user_id=? AND owner='nutrition' AND source_seq>? AND entity_key=?)""",
            Boolean::class.java, user, cursor, date) == true
    }

    private fun JsonNode.reminderSuppressionFrom(target: Long): String? {
        var consumed = 0L
        for (hour in waterHours()) {
            consumed += hour.volumeMl
            // The first drink already prevents reminders for two hours, covering every
            // subsequent drink in this UTC hour even if it is the one reaching the goal.
            if (consumed >= target) return hour.first.toString()
        }
        return null
    }

    private fun JsonNode.belongsTo(zone: String): Boolean {
        val origin = path("zoneProvenance")
        return origin.path("state").stringValue() == "EMPTY" ||
            (origin.path("state").stringValue() == "SINGLE" && origin.path("timezone").stringValue() == zone)
    }
}
