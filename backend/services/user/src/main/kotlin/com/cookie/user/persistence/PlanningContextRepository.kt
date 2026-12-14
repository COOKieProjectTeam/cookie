package com.cookie.user.persistence

import com.cookie.user.domain.*
import com.cookie.contracts.calendar.*
import org.springframework.stereotype.Repository
import java.security.MessageDigest
import java.time.*
import java.util.UUID
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

@Repository
class PlanningContextRepository(private val store: JdbcUserStore) {
    private val db get() = store.jdbc
    private val mapper get() = store.mapper

    fun preferences(user: UUID, until: Instant) = store.read(user, until) { load(user) }

    private fun load(user: UUID): PlanningPreferences {
        val excluded = db.queryForList("""SELECT ingredient_id FROM excluded_ingredients
            WHERE user_id=? ORDER BY ingredient_id""", UUID::class.java, user)
        return db.query("""SELECT * FROM planning_preferences WHERE user_id=?""", { row, _ ->
            PlanningPreferences(
                row.getLong("planning_revision"),
                (row.getArray("meal_template").array as Array<*>).map { PlanningMeal.valueOf(it as String) },
                excluded.requireNoNulls(), row.getObject("weekday_active_minutes", Int::class.javaObjectType),
                row.getObject("weekend_active_minutes", Int::class.javaObjectType),
                row.getString("preferred_difficulty")?.let(Difficulty::valueOf),
                BatchPreference.valueOf(row.getString("batch_cooking_preference")),
            )
        }, user).single()
    }

    /** The patch itself, including explicit nulls, is the intent persisted in the receipt fingerprint. */
    fun patch(user: UUID, key: UUID, patch: JsonNode, until: Instant): PlanningPreferences =
        store.command(user, key, "planning-preferences", patch, PlanningPreferences::class.java, until = until) {
            val current = load(user)
            if (patch.path("expectedRevision").longValue() != current.planningRevision) throw UserFailure("VERSION_CONFLICT", 409)
            val merged = mapper.valueToTree<ObjectNode>(current)
            patch.properties().filter { it.key != "expectedRevision" }.forEach { merged.set(it.key, it.value) }
            val next = mapper.treeToValue(merged, PlanningPreferences::class.java)
            next.validate()
            db.update("""UPDATE planning_preferences SET meal_template=?::text[],weekday_active_minutes=?,
                weekend_active_minutes=?,preferred_difficulty=?,batch_cooking_preference=? WHERE user_id=?""",
                next.mealTemplate.joinToString(",", "{", "}"), next.weekdayActiveMinutes, next.weekendActiveMinutes,
                next.preferredDifficulty?.name, next.batchCookingPreference.name, user)
            if (current.excludedIngredientIds != next.excludedIngredientIds) {
                db.update("DELETE FROM excluded_ingredients WHERE user_id=?", user)
                db.batchUpdate("INSERT INTO excluded_ingredients(user_id,ingredient_id) VALUES (?,?)",
                    next.excludedIngredientIds.map { arrayOf<Any>(user, it) })
            }
            load(user)
        }

    private fun <T : Any> snapshot(user: UUID, until: Instant, read: () -> T): T =
        requireNotNull(store.transactions.execute {
            store.lock(user, shared = true)
            if (store.deleted(user)) throw UserFailure("ACCOUNT_DELETED", 404)
            if (store.calendarNow() >= until) throw UserFailure("ACCESS_EXPIRED", 403)
            if (db.queryForObject("SELECT EXISTS(SELECT FROM profiles WHERE user_id=?)", Boolean::class.java, user) != true)
                throw UserFailure("PROFILE_INCOMPLETE", 409)
            read()
        })

    private fun calendar(user: UUID, revision: Long, day: OpenDay = store.verifiedDay(user)): Map<String, Any> {
        return mapOf("accountId" to user, "calendarRevision" to revision, "timezone" to day.zone.id,
            "openDay" to day.date, "openedAt" to day.openedAt, "closesAt" to day.closesAt, "nextTimezone" to day.nextZone.id,
            "awaitingOpening" to day.awaitingOpening)
    }

    fun calendar(user: UUID, until: Instant) = snapshot(user, until) {
        calendar(user, db.queryForObject("SELECT calendar_revision FROM planning_preferences WHERE user_id=?",
            Long::class.java, user)!!)
    }

    private fun safety(profile: Profile, preferences: PlanningPreferences) = mapOf(
        "accountId" to profile.userId, "planningRevision" to preferences.planningRevision,
        "restrictions" to profile.dietPreferences.map { it.name }.filter {
            it in setOf("VEGAN", "VEGETARIAN", "PESCATARIAN", "GLUTEN_FREE", "LACTOSE_FREE")
        }.sorted(),
        "allergies" to profile.allergies.map { it.name }.sorted(),
        "excludedIngredientIds" to preferences.excludedIngredientIds,
    )

    fun restrictions(user: UUID, until: Instant) = snapshot(user, until) {
        val profile = store.loadProfile(user)
        if (!profile.onboardingCompleted) throw UserFailure("PROFILE_INCOMPLETE", 409)
        safety(profile, load(user))
    }

    fun week(user: UUID, start: LocalDate, until: Instant) = snapshot(user, until) {
        ensure(start.year in 1..9999 && start.plusDays(6).year <= 9999)
        val profile = store.loadProfile(user)
        val prefs = load(user)
        val revisions = db.queryForMap("""SELECT goal_revision,override_revision,calendar_revision FROM profiles
            JOIN planning_preferences USING(user_id) WHERE user_id=?""", user)
        val zones = store.verifiedZones(user)
        val day = CalendarPolicy.current(zones, store.calendarNow()) ?: throw UserFailure("CALENDAR_PENDING", 503)
        val calendar = calendar(user, revisions.getValue("calendar_revision") as Long, day)
        val goals = db.query("""SELECT f.source_seq,c.committed_at,f.envelope->'payload'->'nutritionGoalVersion'
            FROM progress_source_facts f JOIN progress_source_commits c ON c.user_id=f.user_id
            AND f.source_seq BETWEEN c.first_seq AND c.last_seq WHERE f.user_id=?
            AND f.envelope->>'event_type'='user.goal.changed' ORDER BY f.source_seq""", { row, _ ->
            val seq = row.getLong(1)
            val commit = row.getObject(2, OffsetDateTime::class.java).toInstant()
            val goal = mapper.readTree(row.getString(3))
            val local = zones.lastOrNull { it.seq <= seq }?.let { commit.atZone(it.zone).toLocalDate() }
            val minimal = goal.properties().filter { it.key in setOf("id","revision","effectiveFrom","outcome",
                "calories","proteinG","fatG","carbsG","fiberG") }.associate { it.key to it.value }
            CertifiedGoal(minimal, goal.path("revision").longValue(), LocalDate.parse(goal.path("effectiveFrom").asString()),
                goal.path("outcome").asString() == "CALCULATED", commit, local)
        }, user)
        val calendarDays = GoalPolicy.week(zones, goals, start)
        val exclusions = db.query("""SELECT local_date,revision FROM daily_goal_overrides
            WHERE user_id=? AND local_date BETWEEN ? AND ?""", { row, _ ->
            row.getObject(1, LocalDate::class.java) to row.getLong(2)
        }, user, start, start.plusDays(6)).toMap()
        val days = (0L..6L).map { offset ->
            val date = start.plusDays(offset)
            val effective = calendarDays[date]
            val state = when {
                effective?.skipped == true -> "TRAVEL_SKIPPED"
                date < day.date -> "CLOSED"
                date == day.date && !day.awaitingOpening -> "OPEN"
                else -> "FUTURE"
            }
            mapOf("localDate" to date, "targets" to effective?.goal,
                "cheatDay" to (date in exclusions), "overrideRevision" to (exclusions[date] ?: 0L), "calendarState" to state)
        }
        val values = linkedMapOf<String, Any?>(
            "accountId" to user, "profileVersion" to profile.version, "planningRevision" to prefs.planningRevision,
            "goalRevision" to revisions["goal_revision"], "overrideRevision" to revisions["override_revision"],
            "calendar" to calendar, "onboardingCompleted" to profile.onboardingCompleted,
            "safety" to safety(profile, prefs), "dietPreferences" to profile.dietPreferences.map { it.name }.sorted(),
            "preferences" to prefs, "days" to days,
        )
        values["contextDigest"] = java.util.HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(values)))
        values
    }
}
