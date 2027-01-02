package com.cookie.progress

import com.nimbusds.jwt.SignedJWT
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

import com.cookie.testing.ServiceProcesses

class ProgressProcessE2eTest : ServiceProcesses() {
    @Test
    fun acceptedGoalAndDiaryReachProgressAndDriveNotification() {
        val token = registerAndLogin()
        val account = UUID.fromString(SignedJWT.parse(token).jwtClaimsSet.subject)
        val now = Instant.now().truncatedTo(ChronoUnit.MICROS)
        val day = now.atOffset(ZoneOffset.UTC).toLocalDate()
        // The first GET can bootstrap a profile before account.activated
        // arrives. The signed assessment must use the converged version.
        eventually("User applies the registration language before the version-bound preview") {
            assertThat(json(call("user", "/v1/me/profile", token)).path("locale").stringValue()).isEqualTo("en")
        }
        val initial = json(call("user", "/v1/me/profile", token))
        val profile = json(call("user", "/v1/me/profile", token, "PATCH", mapOf(
            "version" to initial.path("version").longValue(), "timezone" to "UTC",
            "sex" to "MALE", "birthDate" to "1996-01-01", "heightCm" to 170, "activityLevel" to "ACTIVE",
            "dietPreferences" to listOf("BALANCED", "GLUTEN_FREE"), "allergies" to listOf("MILK"),
        ), keyed = true))
        assertThat(profile.path("nextStep").asString()).isEqualTo("HEALTH_GOAL")
        val input = mapOf(
            "purpose" to "INITIAL", "profileVersion" to profile.path("version").longValue(), "goalRevision" to 0,
            "currentWeightKg" to 70, "weeklyChangeKg" to 0, "waterMl" to 1500, "individualApproach" to false,
            "measuredAt" to now.minusSeconds(1).toString(), "measurementOffsetMinutes" to 0,
        )
        val preview = json(call("health", "/v1/health/nutrition-assessments", token, "POST", input))
        assertThat(preview.path("outcome").stringValue()).isEqualTo("CALCULATED")
        fun center(field: String) = preview.path(field).path("center").decimalValue()
        val kcal = center("calories")
        postMeal(token, day, mapOf("calories" to kcal, "proteinG" to center("proteinG"), "fatG" to center("fatG"),
            "totalCarbohydrateG" to center("carbsG") + BigDecimal.ONE, "fiberG" to BigDecimal.ONE))

        val accepted = json(call("health", "/v1/health/goals/acceptances", token, "POST",
            mapOf("input" to input, "receipt" to preview.path("receipt").stringValue(),
                "acceptWithoutNumbers" to false), keyed = true))
        assertThat(accepted.path("onboardingCompleted").booleanValue()).isTrue()
        assertThat(accepted.path("latest").path("outcome").stringValue()).isEqualTo("CALCULATED")
        assertThat(accepted.path("goalRevision").longValue()).isEqualTo(1)
        assertThat(accepted.path("hydrationRevision").longValue()).isEqualTo(1)
        assertThat(accepted.path("nextStep").asString()).isEqualTo("DONE")
        eventually("User marks onboarding complete without replacing restrictions") {
            val result = json(call("user", "/v1/me/profile", token))
            assertThat(result.path("onboardingCompleted").booleanValue()).isTrue()
            assertThat(result.path("dietPreferences").toList().map { it.asString() }).contains("GLUTEN_FREE")
            assertThat(result.path("allergies").toList().map { it.asString() }).containsExactly("MILK")
        }
        val dayPath = "/v1/progress/days/$day"
        eventually("Progress applies the first accepted goal to the existing meal") {
            val row = json(call("progress", dayPath, token))
            assertThat(row.path("calendar").path("state").known().stringValue()).isEqualTo("OPEN")
            assertThat(row.path("goal").path("state").known().stringValue()).isEqualTo("CALCULATED")
            assertThat(row.path("goal").path("revision").known().longValue()).isEqualTo(1)
            assertThat(row.path("facts").path("mealCount").known().longValue()).isEqualTo(1)
            assertThat(row.path("facts").path("caloriesKcal").known().stringValue().toBigDecimal()).isEqualByComparingTo(kcal)
            assertThat(row.path("achievement").path("stage").known().stringValue()).isEqualTo("PROVISIONAL")
            assertThat(row.path("achievement").path("outcome").known().stringValue()).isEqualTo("MACROS_MET")
            assertThat(row.path("streak").path("current").known().longValue()).isEqualTo(1)
            assertThat(row.path("streak").path("confirmedBest").known().longValue()).isZero()
            db("progress") { connection ->
                connection.prepareStatement("""SELECT DISTINCT f.owner FROM source_facts f
                    JOIN source_groups g ON g.user_id=f.user_id AND g.owner=f.owner
                      AND f.source_seq BETWEEN g.first_seq AND g.last_seq
                    JOIN source_cursors c ON c.user_id=f.user_id AND c.owner=f.owner AND c.applied_through>=f.source_seq
                    WHERE f.user_id=? AND f.kind IN ('user.goal.changed','nutrition.day.changed')""").use { statement ->
                    statement.setObject(1, account)
                    val certifiedOwners = statement.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getString(1)) } }
                    assertThat(certifiedOwners).containsExactlyInAnyOrder("user", "nutrition")
                }
            }
        }

        val created = call("user", "/v1/me/cheat-days", token, "POST", mapOf("localDate" to day), keyed = true)
        expect(created, 201)
        val cheat = mapper.readTree(created.body())
        val overridePath = "/v1/me/cheat-days/${cheat.path("id").stringValue()}?expectedRevision=${cheat.path("revision").longValue()}"
        val extra = BigDecimal("301")
        postMeal(token, day, mapOf("calories" to extra, "proteinG" to BigDecimal.ZERO, "fatG" to BigDecimal.ZERO,
            "totalCarbohydrateG" to BigDecimal.ZERO, "fiberG" to BigDecimal.ZERO))
        eventually("Notification consumes the protected over-target v2 snapshot") {
            val row = json(call("progress", dayPath, token))
            assertThat(row.path("projectionState").known().stringValue()).isEqualTo("READY")
            assertThat(row.path("achievement").path("outcome").asString("")).isEqualTo("CHEAT_DAY_FROZEN")
            assertThat(row.path("achievement").path("macrosMet").known().booleanValue()).isFalse()
            assertThat(row.path("achievement").path("credit").known().intValue()).isZero()
            assertThat(row.path("streak").path("current").known().longValue()).isZero()
            val snapshot = notificationSnapshot(account, day)
            assertThat(snapshot.path("wireVersion").intValue()).isEqualTo(2)
            // Progress may already be READY while Notification still holds an earlier
            // snapshot. Jackson's strict numeric accessors throw for a JSON null,
            // bypassing the assertion retry. Wait for typed values before comparing.
            val hydration = json(call("health", "/v1/health/goals", token)).path("hydration").path("targetMl")
            val progressTarget = row.path("goal").path("waterTargetMl")
            val notificationTarget = snapshot.path("water").path("targetMl")
            assertThat(hydration.isIntegralNumber).describedAs("Health hydration target").isTrue()
            assertThat(progressTarget.isIntegralNumber).describedAs("Progress hydration target").isTrue()
            assertThat(notificationTarget.isIntegralNumber).describedAs("Notification hydration target").isTrue()
            val waterGoal = hydration.intValue()
            assertThat(waterGoal).isPositive()
            assertThat(progressTarget.intValue()).isEqualTo(waterGoal)
            assertThat(notificationTarget.intValue()).isEqualTo(waterGoal)
            val calories = snapshot.path("calories")
            assertThat(calories.path("goalId").isString).describedAs("Notification goal").isTrue()
            assertThat(calories.path("consumed").isNumber).describedAs("Notification consumed calories").isTrue()
            assertThat(calories.path("high").isNumber).describedAs("Notification upper bound").isTrue()
            assertThat(calories.path("goalId").stringValue()).isEqualTo(row.path("goal").path("id").stringValue())
            assertThat(calories.path("consumed").decimalValue()).isEqualByComparingTo(kcal + extra)
            assertThat(calories.path("consumed").decimalValue()).isGreaterThan(calories.path("high").decimalValue())
            assertThat(calories.path("unlimitedCalories").booleanValue()).isTrue()
        }
        expect(call("notification", "/v1/notifications/devices", token, "POST", mapOf(
            "platform" to "ANDROID", "token" to "synthetic-fcm-token", "deviceId" to "progress-e2e",
        )), 201)
        expect(call("notification", "/v1/notifications/settings", token, "PATCH", mapOf(
            "timezone" to "UTC", "goalWarning" to mapOf("enabled" to true),
            "water" to mapOf("enabled" to false), "food" to mapOf("enabled" to false),
            "weighIn" to mapOf("enabled" to false), "quietHours" to mapOf("start" to "00:00", "end" to "00:00"),
        )), 200)
        eventually("Scheduler completes its evaluation without a calorie warning for CHEAT_DAY") {
            assertThat(notificationCount(
                "SELECT count(*) FROM reminder_deadlines WHERE user_id=? AND due_at>clock_timestamp()", account,
            )).isOne()
            assertThat(warnings(account)).isZero()
        }
        expect(call("user", overridePath, token, "DELETE", keyed = true), 204)
        eventually("Removing the override allows one scheduler occurrence and push job for the same intake") {
            val row = json(call("progress", dayPath, token))
            assertThat(row.path("projectionState").known().stringValue()).isEqualTo("READY")
            assertThat(row.path("achievement").path("outcome").asString("")).isEqualTo("OUT_OF_TARGET")
            assertThat(row.path("streak").path("current").known().longValue()).isEqualTo(1)
            assertThat(notificationSnapshot(account, day).path("calories").path("unlimitedCalories").known().booleanValue()).isFalse()
            assertThat(warnings(account)).isOne()
            assertThat(notificationCount("""SELECT count(*) FROM delivery_jobs j JOIN reminder_occurrences o
                ON o.id=j.occurrence_id WHERE o.user_id=? AND o.kind='CALORIES_EXCEEDED'""", account)).isOne()
        }

        // Moving a drink changes reminder timing even when both services keep the same total.
        val target = notificationSnapshot(account, day).path("water").path("targetMl").intValue()
        val evening = day.atTime(19, 30).toInstant(ZoneOffset.UTC).toString()
        val entry = call("nutrition", "/v1/water", token, "POST", mapOf(
            "clientGeneratedId" to UUID.randomUUID(), "localDate" to day.toString(),
            "consumedAt" to evening, "timezone" to "UTC", "amountMl" to target,
        ))
        expect(entry, 201)
        fun checkWater(instant: String) = eventually("Notification receives water goal timing for $instant") {
            val water = notificationSnapshot(account, day).path("water")
            assertThat(water.path("reminderSuppressionFrom").asString("")).isEqualTo(instant)
            assertThat(water.path("consumedMl").intValue()).isEqualTo(target)
            assertThat(water.path("targetMl").intValue()).isEqualTo(target)
        }
        checkWater(evening)
        val morning = day.atTime(8, 15).toInstant(ZoneOffset.UTC).toString()
        val entryId = mapper.readTree(entry.body()).path("id").stringValue()
        expect(call("nutrition", "/v1/water/$entryId", token, "PATCH",
            mapOf("version" to 1, "consumedAt" to morning)), 200)
        checkWater(morning)

        val recalc = mapOf("purpose" to "RECALC", "weeklyChangeKg" to 0, "individualApproach" to true,
            "profileVersion" to profile.path("version").longValue(), "goalRevision" to 1)
        val unsupported = json(call("health", "/v1/health/nutrition-assessments", token, "POST", recalc))
        assertThat(unsupported.path("outcome").asString()).isEqualTo("NO_CALORIE_GOAL")
        val consent = mapOf("input" to recalc, "receipt" to unsupported.path("receipt").stringValue(),
            "acceptWithoutNumbers" to true)
        val accept = call("health", "/v1/health/goals/acceptances", token, "POST", consent, keyed = true)
        val result = json(accept)
        assertThat(result.path("goalRevision").longValue()).isEqualTo(2)
        assertThat(result.path("hydrationRevision").longValue()).isEqualTo(1)
        val cleared = json(call("health", "/v1/health/goals/water", token, "PUT",
            mapOf("hydrationRevision" to 1), keyed = true))
        assertThat(cleared.path("hydrationRevision").longValue()).isEqualTo(2)
        assertThat(json(http.send(accept.request(), java.net.http.HttpResponse.BodyHandlers.ofString()))).isEqualTo(result)
        eventually("Direct Health decisions and one initial weight reach the Progress inbox") {
            db("progress") { connection ->
                connection.prepareStatement("""SELECT kind, count(*) FROM source_facts
                    WHERE user_id=? AND kind IN ('health.goal.changed', 'health.weight.changed') GROUP BY kind""").use { query ->
                    query.setObject(1, account)
                    val counts = query.executeQuery().use { rows ->
                        buildMap { while (rows.next()) put(rows.getString(1), rows.getLong(2)) }
                    }
                    assertThat(counts).containsEntry("health.goal.changed", 3L).containsEntry("health.weight.changed", 1L)
                }
            }
        }
        eventually("Withdrawing a goal preserves facts and clears thresholds in Notification") {
            val row = json(call("progress", dayPath, token))
            assertThat(row.path("goal").path("state").asString()).isEqualTo("NO_CALORIE_GOAL")
            assertThat(row.path("achievement").path("outcome").asString()).isEqualTo("NOT_APPLICABLE")
            assertThat(row.path("streak").path("current").known().longValue()).isEqualTo(1)
            assertThat(row.path("streak").path("best").known().longValue()).isEqualTo(1)
            assertThat(row.path("facts").path("caloriesKcal").asString().toBigDecimal()).isEqualByComparingTo(kcal + extra)
            assertThat(row.path("facts").path("waterMl").intValue()).isEqualTo(target)
            val snapshot = notificationSnapshot(account, day)
            assertThat(snapshot.path("calories").path("goalState").asString()).isEqualTo("NO_CALORIE_GOAL")
            assertThat(snapshot.path("calories").path("low").isNull).isTrue()
            assertThat(snapshot.path("water").path("targetMl").isNull).isTrue()
        }
    }

    // A previous asynchronous projection can contain unknown facts or goals. Awaitility
    // retries assertion failures, while Jackson numeric access on null aborts the poll.
    private fun JsonNode.known(): JsonNode {
        assertThat(isMissingNode || isNull).describedAs("projection field is present").isFalse()
        return this
    }

    private fun postMeal(token: String, day: LocalDate, nutrition: Map<String, BigDecimal>) {
        val item = mapOf("source" to mapOf("type" to "MANUAL"), "name" to "Test food", "baseUnit" to "G",
            "amount" to mapOf("value" to 100, "unit" to "G"), "nutritionPer100" to nutrition)
        expect(call("nutrition", "/v1/diary/meals", token, "POST", mapOf(
            "clientGeneratedId" to UUID.randomUUID(), "localDate" to day.toString(),
            "eatenAt" to Instant.now().truncatedTo(ChronoUnit.MICROS).toString(), "timezone" to "UTC",
            "dishes" to listOf(mapOf("name" to "Test meal", "items" to listOf(item))),
        )), 201)
    }

    private fun notificationSnapshot(account: UUID, day: LocalDate): JsonNode = db("notification") { connection ->
        connection.prepareStatement("SELECT payload::text FROM event_projections WHERE user_id=? AND kind='PROGRESS' AND entity_id=?").use {
            it.setObject(1, account)
            it.setString(2, "UTC:$day")
            it.executeQuery().use { rows ->
                assertThat(rows.next()).isTrue()
                mapper.readTree(rows.getString(1))
            }
        }
    }

    private fun warnings(account: UUID) = notificationCount(
        "SELECT count(*) FROM reminder_occurrences WHERE user_id=? AND kind IN ('CALORIES_EXCEEDED','CALORIES_UNDER_TARGET')", account,
    )

    private fun notificationCount(sql: String, account: UUID): Long = db("notification") { connection ->
        connection.prepareStatement(sql).use {
            it.setObject(1, account)
            it.executeQuery().use { rows -> check(rows.next()); rows.getLong(1) }
        }
    }

}
