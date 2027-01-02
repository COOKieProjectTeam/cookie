package com.cookie.user.persistence

import tools.jackson.databind.JsonNode
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** Health owns the decisions. User orders their projection into the existing calendar commit log. */
internal class HealthGoalEvents(private val store: JdbcUserStore) {
    private val db get() = store.jdbc

    fun handle(bytes: ByteArray) {
        val change = try {
            require(bytes.size in 1..65536)
            val event = store.mapper.readTree(bytes)
            require(event.path("producer").asString() == "health" && event.path("event_type").asString() == "health.goal.changed")
            require(event.positive("event_version") == 1L && event.path("aggregate_type").asString() == "health_goal")
            Instant.parse(event.path("occurred_at").asString())
            val payload = event.path("payload")
            val user = payload.uuid("userId")
            require(user == event.uuid("aggregate_id"))
            val goal = payload.path("nutritionGoalVersion")
            val water = payload.path("hydrationGoalVersion")
            require(goal.isObject || water.isObject)
            for (value in listOf(goal, water).filter { it.isObject }) {
                value.uuid("id")
                value.positive("revision")
                LocalDate.parse(value.path("effectiveFrom").asString())
            }
            if (goal.isObject) {
                require(goal.path("outcome").asString() in setOf("CALCULATED", "NO_CALORIE_GOAL", "PAUSED"))
                if (goal.path("outcome").asString() == "CALCULATED") {
                    for (field in listOf("calories", "proteinG", "fatG", "carbsG")) require(goal.path(field).isObject)
                }
            }
            if (water.isObject && !water.path("targetMl").isNull) require(water.positive("targetMl") <= Int.MAX_VALUE)
            Change(event.uuid("event_id"), user, event.positive("aggregate_version"), payload)
        } catch (_: Exception) {
            throw InvalidUserEvent("invalid_health_goal")
        }
        val user = change.user
        var firstBatch = true
        // At most 61 journal facts per transaction (30 pairs plus onboarding).
        // Even a duplicate delivery drains the tail after a crash between batches.
        do {
            val more = store.transactions.execute {
                store.lock(user)
                val inserted = firstBatch && db.update("""INSERT INTO inbox_events(consumer_name,event_id,event_type)
                    VALUES (?,?,'health.goal.changed') ON CONFLICT DO NOTHING""", LifecycleEvents.CONSUMER, change.id) == 1
                if (store.deleted(user)) return@execute false
                // The profile must predate a Health acceptance. Never bootstrap from a goal.
                var seq = db.queryForObject("SELECT health_goal_seq FROM profiles WHERE user_id=?", Long::class.java, user)!!
                if (inserted && change.seq > seq) {
                    db.update("""INSERT INTO pending_health_changes(user_id,seq,payload)
                        VALUES (?,?,?::jsonb) ON CONFLICT DO NOTHING""", user, change.seq, change.payload.toString())
                }
                val start = seq
                // Persist gaps instead of pinning every pending JetStream ACK behind one delayed message.
                while (seq - start < 30) {
                    val payload = db.query(
                        "DELETE FROM pending_health_changes WHERE user_id=? AND seq=? RETURNING payload::text",
                        { row, _ -> store.mapper.readTree(row.getString(1)) }, user, seq + 1,
                    ).singleOrNull() ?: break
                    project(user, payload)
                    seq++
                }
                if (seq > start) db.update("UPDATE profiles SET health_goal_seq=? WHERE user_id=?", seq, user)
                seq - start == 30L
            }
            firstBatch = false
        } while (more == true)
    }

    private fun project(user: UUID, payload: JsonNode) {
        val goal = payload.path("nutritionGoalVersion")
        if (goal.isObject) {
            val revision = goal.positive("revision")
            val completed = store.loadProfile(user).onboardingCompleted
            val accepted = goal.path("outcome").asString() != "PAUSED"
            val changed = db.update("""UPDATE profiles SET goal_revision=?, onboarding_completed=onboarding_completed OR ?
                WHERE user_id=? AND goal_revision<?""", revision, accepted, user, revision)
            if (changed == 1) {
                if (accepted && !completed) {
                    store.bump(user)
                    store.profileEvent(store.loadProfile(user), listOf("onboardingCompleted"))
                }
                store.event(user, "user.goal.changed", store.bump(user), mapOf(
                    "userId" to user, "nutritionGoalVersion" to goal,
                ), 2)
            }
        }
        val water = payload.path("hydrationGoalVersion")
        if (water.isObject) {
            val revision = water.positive("revision")
            if (db.update("UPDATE profiles SET hydration_revision=? WHERE user_id=? AND hydration_revision<?",
                    revision, user, revision) == 1) {
                store.event(user, "user.hydration_goal.changed", store.bump(user), mapOf(
                    "userId" to user, "revision" to revision, "targetMl" to water.path("targetMl"), "healthOwned" to true,
                    "effectiveFrom" to water.path("effectiveFrom"), "id" to water.path("id"),
                ))
            }
        }
    }

    private data class Change(val id: UUID, val user: UUID, val seq: Long, val payload: JsonNode)

    private fun JsonNode.uuid(key: String) = UUID.fromString(path(key).asString()).also {
        require(it.toString() == path(key).asString())
    }

    private fun JsonNode.positive(key: String): Long = path(key).let {
        require(it.isIntegralNumber && it.canConvertToLong() && it.longValue() > 0)
        it.longValue()
    }

    companion object { const val SUBJECT = "cookie.events.health.goal.changed.v1" }
}
