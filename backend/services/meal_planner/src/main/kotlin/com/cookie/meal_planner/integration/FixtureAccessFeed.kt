package com.cookie.meal_planner.integration

import com.cookie.meal_planner.MealPlannerFailure
import com.cookie.meal_planner.config.MealPlannerProperties
import com.cookie.meal_planner.persistence.MealPlannerDatabase
import com.cookie.meal_planner.persistence.ProAccessProjection
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/** Dev/test transport only. A restart replays snapshots. Account revisions survive the restart. */
@Component
class FixtureAccessFeed(
    private val source: FixtureEntitlements, private val projection: ProAccessProjection,
    private val settings: MealPlannerProperties, private val db: MealPlannerDatabase,
) {
    private var cursor = ""

    @Scheduled(fixedDelay = 5000)
    fun poll() {
        if (settings.fixtureOrigin.isBlank() || settings.mode != "api" || !settings.messagingEnabled) return
        runCatching { refresh() }.onFailure { db.metrics.counter("cookie.meal_planner.access.feed.failures").increment() }
    }

    @Synchronized
    fun refresh() {
        val batch = source.changes(cursor)
        var failed = false
        for (snapshot in batch.changes) {
            try {
                projection.accept(snapshot)
            } catch (failure: Exception) {
                // Deletion is final. Retry other errors without starving unrelated accounts.
                if (failure !is MealPlannerFailure || failure.status != 404) failed = true
            }
        }
        if (failed) throw MealPlannerFailure("ENTITLEMENT_UNAVAILABLE",503)
        cursor = batch.cursor
    }
}
