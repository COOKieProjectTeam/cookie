package com.cookie.user.persistence

import com.cookie.user.domain.*
import com.cookie.contracts.calendar.*
import org.springframework.stereotype.Repository
import java.security.MessageDigest
import java.time.*
import java.util.UUID

@Repository
class PlanningContextRepository(private val store: JdbcUserStore) {
    private val db get() = store.jdbc
    private val mapper get() = store.mapper

    fun exclusions(user: UUID, until: Instant) = store.read(user, until) { loadExclusions(user) }

    private fun loadExclusions(user: UUID) = db.query(
        "SELECT planning_revision, excluded_ingredient_ids FROM planning_constraints WHERE user_id=?",
        { row, _ ->
            val ids = (row.getArray("excluded_ingredient_ids").array as Array<*>).map { it as UUID }
            IngredientExclusionSnapshot(row.getLong("planning_revision"), ids)
        }, user,
    ).single()

    fun replaceExclusions(
        user: UUID, key: UUID, expectedRevision: Long, excludedIngredientIds: Set<UUID>, until: Instant,
    ): IngredientExclusionSnapshot {
        ensure(expectedRevision > 0 && excludedIngredientIds.size <= 256)
        // UUID text order matches PostgreSQL uuid ordering, including values with the top bit set.
        val ids = excludedIngredientIds.sortedBy(UUID::toString)
        return store.command(user, key, "ingredient-exclusions", listOf(expectedRevision, ids),
            IngredientExclusionSnapshot::class.java, until) {
            val changed = db.update("""UPDATE planning_constraints SET excluded_ingredient_ids=?::uuid[]
                WHERE user_id=? AND planning_revision=?""", ids.joinToString(",", "{", "}"), user, expectedRevision)
            if (changed != 1) throw UserFailure("VERSION_CONFLICT", 409)
            loadExclusions(user)
        }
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

    fun healthProfile(user: UUID, includeHistory: Boolean, until: Instant, after: Long = 0L) = snapshot(user, until) {
        val profile = store.loadProfile(user)
        // Exclude diet, allergies, locale and all command evidence. Profile reads
        // stay available while the calendar capture worker catches up.
        val day = try {
            store.verifiedDay(user)
        } catch (failure: UserFailure) {
            if (failure.code != "CALENDAR_PENDING") throw failure
            null
        }
        val next = day?.let {
            maxOf(it.closesAt, it.date.plusDays(1).atStartOfDay(it.nextZone).toInstant()).atZone(it.nextZone).toLocalDate()
        }
        val history = if (includeHistory) AcceptedGoalHistory(store).frozenPage(user, after)
            else mapOf("legacyGoals" to emptyList<String>(), "legacyHydration" to emptyList<String>())
        mapOf(
            "accountId" to user, "profileVersion" to profile.version, "timezone" to profile.timezone,
            "sex" to profile.sex?.name, "birthDate" to profile.birthDate, "heightCm" to profile.heightCm,
            "activity" to profile.activityLevel?.name, "onboardingCompleted" to profile.onboardingCompleted,
            "openDay" to day?.date, "nextDay" to next,
        ).filterValues { it != null } + history
    }

    private fun calendar(user: UUID, revision: Long, day: OpenDay = store.verifiedDay(user)): Map<String, Any> {
        return mapOf("accountId" to user, "calendarRevision" to revision, "timezone" to day.zone.id,
            "openDay" to day.date, "openedAt" to day.openedAt, "closesAt" to day.closesAt, "nextTimezone" to day.nextZone.id,
            "awaitingOpening" to day.awaitingOpening)
    }

    fun calendar(user: UUID, until: Instant) = snapshot(user, until) {
        calendar(user, db.queryForObject("SELECT calendar_revision FROM planning_constraints WHERE user_id=?",
            Long::class.java, user)!!)
    }

    private fun safety(profile: Profile, exclusions: IngredientExclusionSnapshot) = mapOf(
        "accountId" to profile.userId, "planningRevision" to exclusions.planningRevision,
        "restrictions" to profile.dietPreferences.map { it.name }.filter {
            it in setOf("VEGAN", "VEGETARIAN", "PESCATARIAN", "GLUTEN_FREE", "LACTOSE_FREE")
        }.sorted(),
        "allergies" to profile.allergies.map { it.name }.sorted(),
        "excludedIngredientIds" to exclusions.excludedIngredientIds,
    )

    fun restrictions(user: UUID, until: Instant) = snapshot(user, until) {
        val profile = store.loadProfile(user)
        if (!profile.onboardingCompleted && profile.nextStep() == "PROFILE") throw UserFailure("PROFILE_INCOMPLETE", 409)
        safety(profile, loadExclusions(user))
    }

    fun week(user: UUID, start: LocalDate, until: Instant) = snapshot(user, until) {
        ensure(start.year in 1..9999 && start.plusDays(6).year <= 9999)
        val profile = store.loadProfile(user)
        val ingredients = loadExclusions(user)
        val revisions = db.queryForMap("""SELECT override_revision,calendar_revision FROM profiles
            JOIN planning_constraints USING(user_id) WHERE user_id=?""", user)
        val zones = store.verifiedZones(user)
        val day = CalendarPolicy.current(zones, store.calendarNow()) ?: throw UserFailure("CALENDAR_PENDING", 503)
        val calendar = calendar(user, revisions.getValue("calendar_revision") as Long, day)
        val calendarDays = GoalPolicy.week(zones, emptyList<CertifiedGoal<Unit>>(), start)
        val exclusions = db.query("""SELECT local_date,revision FROM daily_goal_overrides
            WHERE user_id=? AND local_date BETWEEN ? AND ?""", { row, _ ->
            row.getObject(1, LocalDate::class.java) to row.getLong(2)
        }, user, start, start.plusDays(6)).toMap()
        val values = linkedMapOf<String, Any?>(
            "accountId" to user, "profileVersion" to profile.version, "planningRevision" to ingredients.planningRevision,
            "goalRevision" to 0L, "overrideRevision" to revisions["override_revision"],
            "calendar" to calendar, "onboardingCompleted" to profile.onboardingCompleted,
            "safety" to safety(profile, ingredients), "dietPreferences" to profile.dietPreferences.map { it.name }.sorted(),
        )
        values.putAll(planningDates(start, day, calendarDays, exclusions))
        values["contextDigest"] = java.util.HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(values)))
        values
    }
}

internal fun <T : Any> planningDates(
    start: LocalDate, day: OpenDay, calendarDays: Map<LocalDate, ProjectedDate<T>>, overrides: Map<LocalDate, Long>,
): Map<String, Any> {
    val dates = List(7) { start.plusDays(it.toLong()) }
    val days = dates.map { date ->
        val effective = calendarDays[date]
        val state = when {
            effective?.skipped == true -> "TRAVEL_SKIPPED"
            date < day.date -> "CLOSED"
            date == day.date && !day.awaitingOpening -> "OPEN"
            else -> "FUTURE"
        }
        buildMap<String, Any> {
            put("localDate", date)
            put("calendarState", state)
            val applied = overrides[date]?.takeUnless { state == "TRAVEL_SKIPPED" }
            put("cheatDay", applied != null)
            put("overrideRevision", applied ?: 0L)
        }
    }
    return mapOf("days" to days)
}
