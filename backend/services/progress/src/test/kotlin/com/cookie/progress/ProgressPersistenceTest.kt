package com.cookie.progress

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.time.LocalDate
import java.time.Clock
import java.util.UUID

@Tag("integration")
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProgressPersistenceTest {
    private val mapper = JsonMapper.builder().findAndAddModules().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build()
    private lateinit var store: ProgressStore
    private lateinit var inbox: ProgressInbox
    private val historicalUser = UUID.randomUUID()
    private val historicalDate = LocalDate.parse("2026-10-10")

    @BeforeAll
    fun migrate() {
        val source = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
        JdbcTemplate(source).execute("CREATE ROLE progress_app LOGIN PASSWORD 'local-integration'")
        Flyway.configure().dataSource(source).target("4").load().migrate()
        val runtime = DriverManagerDataSource(postgres.jdbcUrl, "progress_app", "local-integration")
        store = ProgressStore(JdbcTemplate(runtime), TransactionTemplate(DataSourceTransactionManager(runtime)), mapper)
        inbox = ProgressInbox(store, mapper)
        val start = historicalDate.atStartOfDay(java.time.ZoneOffset.UTC).toOffsetDateTime()
        store.jdbc.update("INSERT INTO progress_accounts(user_id,confirmed_streak,confirmed_best) VALUES (?,8,8)", historicalUser)
        store.jdbc.update("""INSERT INTO calendar_days(user_id,local_date,zone_id,state,opened_at,closes_at,profile_seq)
            VALUES (?,?,'UTC','CLOSED',?,?,1)""", historicalUser, historicalDate, start, start.plusDays(1))
        store.jdbc.update("""INSERT INTO day_results(user_id,local_date,outcome,cheat_day,credit,streak_before,streak_after,
            nutrition_before_seq,user_before_seq,facts) VALUES (?,?,'CHEAT_DAY_CREDIT',true,1,7,8,0,2,'{}')""",
            historicalUser, historicalDate)
        Flyway.configure().dataSource(source).load().migrate()
    }

    @Test
    fun `upgrading preserves credits and streaks from closed cheat days`() {
        val calendar = ProgressCalendar(store, mapper, Clock.systemUTC())
        val day = calendar.confirmed(historicalUser, historicalDate)!!
        assertEquals("CHEAT_DAY_CREDIT", day.result.outcome.name)
        assertEquals(1, day.result.credit)
        assertEquals(7L, day.before)
        assertEquals(8L, day.after)
        assertEquals(8L, calendar.streak(historicalUser).first.best)
        assertThrows(DataAccessException::class.java) {
            store.jdbc.update("UPDATE day_results SET credit=0 WHERE user_id=?", historicalUser)
        }
    }

    @Test
    fun `complete source groups atomically in sequence without blocking independent owners`() {
        val user = UUID.randomUUID()
        val other = UUID.randomUUID()
        receive(user, "nutrition.progress_commit.recorded", "nutrition", data = mapOf(
            "firstSeq" to 1, "lastSeq" to 2, "committedAt" to "2026-11-18T20:50:00Z", "endLsn" to "0/A100",
        ))
        val lateId = UUID.randomUUID()
        food(user, "2026-11-19", 2, 1, lateId)
        assertEquals(0L, store.cursor(user, "nutrition"))
        assertNull(store.latest(user, "nutrition.day.changed", "2026-11-19"))
        receive(user, "health.connection_summary.changed", "health", revision = 1, data = mapOf("activeConnectionCount" to 0))
        assertNotNull(store.latest(user, "health.connection_summary.changed", user.toString()))
        assertNull(store.latest(other, "health.connection_summary.changed", user.toString()))
        food(user, "2026-11-18", 1, 2)
        assertEquals(2L, store.cursor(user, "nutrition"))
        food(user, "2026-11-19", 2, 1, lateId)
        assertEquals("9000000000000.001", store.latest(user, "nutrition.day.changed", "2026-11-19")!!
            .payload.path("nutritionTotals").quantity("calories")!!.toPlainString())
        assertThrows(DataAccessException::class.java) { store.jdbc.update("UPDATE source_facts SET payload='{}'") }
        assertEquals(0, store.jdbc.update("DELETE FROM progress_accounts WHERE user_id=?", user))
        receive(user, "account.deletion.requested", "identity", data = mapOf(
            "accountId" to user, "deletionRequestId" to UUID.randomUUID(), "requestedAt" to "2026-11-18T21:00:00Z",
        ))
        food(user, "2026-11-19", 3, 2)
        assertTrue(store.deleted(user))
        assertNull(store.latest(user, "nutrition.day.changed", "2026-11-19"))
        assertEquals(0L, store.cursor(user, "nutrition"))
    }

    @Test
    fun `retention gaps latch reconciliation across restart and block reads`() {
        val operator = JdbcTemplate(DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password))
        val birth = Instant.parse("2026-11-18T19:00:00Z")
        val genesis = ProgressEvidenceGate.BrokerState(birth, birth, ProgressEvidenceGate.Sample(1, 0, 0), 0, 0, 0)
        val drained = genesis.copy(retained = ProgressEvidenceGate.Sample(1, 10, 1), ackFloor = 9, ackDeliveryFloor = 3)
        val gate = ProgressEvidenceGate(store)
        fun resetAsOperator() {
            operator.execute("TRUNCATE progress_broker_checkpoint, progress_broker_receipts")
        }
        for (mismatch in listOf(
            drained.copy(retained = ProgressEvidenceGate.Sample(15, 15, 0)),
            drained.copy(retained = ProgressEvidenceGate.Sample(1, 11, 2), ackFloor = 11, ackDeliveryFloor = 4),
            drained.copy(ackDeliveryFloor = 2),
            drained.copy(retained = ProgressEvidenceGate.Sample(1, 9, 1)),
            drained.copy(configurationMatches = false),
            drained.copy(consumerCreated = birth.plusSeconds(1)),
        )) {
            resetAsOperator()
            gate.inspect { genesis }
            store.recordBrokerReceipt(9)
            gate.inspect { drained }
            assertTrue(gate.ready())
            gate.inspect { mismatch }
            assertFalse(gate.ready())
            assertThrows(DataAccessException::class.java) {
                store.jdbc.update("UPDATE progress_broker_checkpoint SET reconciliation_required=false")
            }
            val restart = ProgressEvidenceGate(store)
            restart.inspect { drained }
            assertFalse(restart.ready())
            assertThrows(ProgressFailure::class.java) { restart.requireReadable() }
        }
        resetAsOperator()
        gate.inspect { drained }
        assertFalse(gate.ready())
    }

    @Test
    fun `midnight waits for both cuts and late corrections do not rewrite achievements`() {
        val user = UUID.randomUUID()
        val date = LocalDate.parse("2026-11-18")
        val boundary = Instant.parse("2026-11-18T21:00:00Z")
        val calendar = ProgressCalendar(store, mapper, Clock.systemUTC())
        userBaseline(user)
        group(user, "user", 1, 2, "2026-11-18T09:00:00Z", "0/B100")
        calendar.run(user, boundary.minusSeconds(30))
        assertEquals("OPEN", calendar.active(user)?.state)
        assertEquals(boundary, calendar.active(user)?.closesAt)
        food(user, date.toString(), 2, 2, calories = "2490.000", protein = "100")
        group(user, "nutrition", 2, 2, boundary.toString(), "0/B102")
        cut(user, "nutrition", boundary, 1, 2, "0/B103")
        cut(user, "user", boundary, 2, 2, "0/B104")
        calendar.run(user, boundary.plusSeconds(5))
        assertEquals("CLOSING", calendar.active(user)?.state)
        assertNull(calendar.confirmed(user, date))
        food(user, date.toString(), 1, 1, calories = "2000.000", protein = "100")
        group(user, "nutrition", 1, 1, "2026-11-18T20:59:58Z", "0/B101")
        calendar.run(user, boundary.plusSeconds(6))
        assertNull(calendar.confirmed(user, date))
        val result = calendar.assessClosed(user, calendar.day(user, date)!!, calendar.streak(user).first, null, false)
        assertEquals("MACROS_MET", result.result.outcome.name)
        assertEquals(1L, result.after)
        assertEquals("2490.000", store.latest(user, "nutrition.day.changed", date.toString()).food().calories!!.toPlainString())
        assertEquals("2000.000", result.facts.path("nutritionTotals").quantity("calories")!!.toPlainString())
        calendar.run(user, boundary.plusSeconds(7))
        assertEquals(0L, calendar.streak(user).first.best)
        assertEquals(date.plusDays(1), calendar.active(user)?.date)
        assertNull(calendar.confirmed(user, date))
    }

    @Test
    fun `a cheat day freezes both streaks unless removed before the cut and preserves the actual intake`() {
        val date = LocalDate.parse("2026-11-18")
        val boundary = Instant.parse("2026-11-18T21:00:00Z")
        val clock = Clock.fixed(boundary.minusSeconds(1), java.time.ZoneOffset.UTC)
        val calendar = ProgressCalendar(store, mapper, clock)
        val reads = ProgressReads(store, calendar, clock, mapper)
        for (remove in listOf(false, true)) {
            val user = UUID.randomUUID()
            userBaseline(user)
            group(user, "user", 1, 2, "2026-11-18T09:00:00Z", "0/D100")
            store.jdbc.update("UPDATE progress_accounts SET confirmed_streak=7,confirmed_best=7 WHERE user_id=?", user)
            food(user, date.toString(), 1, 1, calories = "2000", protein = "100")
            group(user, "nutrition", 1, 1, "2026-11-18T19:00:00Z", "0/D101")
            receive(user, "user.goal_override.changed", "user", wire = 3, revision = 3, data = mapOf(
                "localDate" to date.toString(), "changeId" to UUID.randomUUID(), "sourceSeq" to 3,
                "validBefore" to boundary.toString(), "previousOverride" to null, "override" to "CHEAT_DAY",
            ))
            group(user, "user", 3, 3, "2026-11-18T20:00:00Z", "0/D102")
            calendar.run(user)
            fun row() = mapper.valueToTree<tools.jackson.databind.JsonNode>(reads.day(user, date))
            assertEquals(7L, row().path("streak").path("current").longValue())
            assertEquals("CHEAT_DAY_FROZEN", row().path("achievement").path("outcome").stringValue())
            if (remove) {
                receive(user, "user.goal_override.changed", "user", wire = 3, revision = 4, data = mapOf(
                    "localDate" to date.toString(), "changeId" to UUID.randomUUID(), "sourceSeq" to 4,
                    "validBefore" to boundary.toString(), "previousOverride" to "CHEAT_DAY", "override" to null,
                ))
                group(user, "user", 4, 4, "2026-11-18T20:59:58Z", "0/D103")
            }
            val seq = if (remove) 4L else 3L
            val preview = row().path("achievement")
            cut(user, "user", boundary, seq, seq, "0/D104")
            cut(user, "nutrition", boundary, 1, 1, "0/D105")
            calendar.run(user, boundary.plusSeconds(1))
            calendar.run(user, boundary.plusSeconds(2))
            val settled = row().path("achievement")
            assertEquals("PROVISIONAL", preview.path("stage").stringValue())
            assertEquals("PROVISIONAL", settled.path("stage").stringValue())
            val length = if (remove) 8L else 7L
            for (result in listOf(preview, settled)) {
                assertEquals(if (remove) "MACROS_MET" else "CHEAT_DAY_FROZEN", result.path("outcome").stringValue())
                assertEquals(if (remove) 1 else 0, result.path("credit").intValue())
                assertTrue(result.path("macrosMet").booleanValue())
                assertEquals(7L, result.path("streakBefore").longValue())
                assertEquals(length, result.path("streakAfter").longValue())
            }
            assertEquals(7L, calendar.streak(user).first.best)
            assertEquals(length, row().path("streak").path("best").longValue())
            val summary = mapper.valueToTree<tools.jackson.databind.JsonNode>(reads.range(user, date, date)).path("summary")
            assertEquals(1, summary.path("closedFoodDays").intValue())
            assertEquals(if (remove) 1 else 0, summary.path("creditedDays").intValue())
            assertEquals(if (remove) 0 else 1, summary.path("outcomes").path("CHEAT_DAY_FROZEN").intValue())
            val third = boundary.plusSeconds(86400)
            cut(user, "user", third, seq, seq, "0/D106")
            cut(user, "nutrition", third, 1, 1, "0/D107", 1)
            repeat(2) { calendar.run(user, third.plusSeconds(1)) }
            assertEquals("FINAL", row().path("achievement").string("stage"))
            assertEquals(length, calendar.confirmed(user, date)?.after)
            assertEquals(length, calendar.streak(user).first.best)
            assertTrue(calendar.confirmed(user, date)?.result?.macrosMet == true)
            // The empty ordinary day is a real opening and breaks the chain.
            assertEquals(0L, row().path("streak").path("current").longValue())
        }
    }

    @Test
    fun `westward travel retains the fixed closing and does not open a repeated date`() {
        val user = UUID.randomUUID()
        val date = LocalDate.parse("2026-11-18")
        val boundary = Instant.parse("2026-11-18T21:00:00Z")
        val calendar = ProgressCalendar(store, mapper, Clock.systemUTC())
        userBaseline(user)
        group(user, "user", 1, 2, "2026-11-18T09:00:00Z", "0/C100")
        calendar.run(user, boundary.minusSeconds(200))
        receive(user, "user.profile.updated", "user", revision = 3, data = mapOf(
            "sourceSeq" to 3, "timezone" to "Europe/Berlin", "baseline" to false, "hasAcceptedGoal" to true, "goalRevision" to 1,
        ))
        group(user, "user", 3, 3, "2026-11-18T20:58:00Z", "0/C101")
        cut(user, "user", boundary, 3, 3, "0/C102")
        cut(user, "nutrition", boundary, 0, 0, "0/C103")
        calendar.run(user, boundary.plusSeconds(1))
        val berlinOpening = boundary.plusSeconds(7200)
        calendar.run(user, berlinOpening.minusSeconds(1))
        assertEquals("CLOSED", calendar.day(user, date)?.state)
        assertEquals("Europe/Moscow", calendar.day(user, date)?.zone?.id)
        assertNull(calendar.active(user))
        val reads = ProgressReads(store, calendar, Clock.fixed(berlinOpening.minusSeconds(1), java.time.ZoneOffset.UTC), mapper)
        assertNull(reads.weights(user, date, date)["targetWeightKg"])
        food(user, date.toString(), 1, 1, calories = "0")
        group(user, "nutrition", 1, 1, boundary.plusSeconds(10).toString(), "0/C103")
        val repeated = mapper.valueToTree<tools.jackson.databind.JsonNode>(reads.today(user))
        assertEquals(date.toString(), repeated.string("date"))
        assertEquals(1L, repeated.path("streak").path("current").longValue())
        assertNull(calendar.confirmed(user, date))
        cut(user, "user", berlinOpening, 3, 3, "0/C104")
        calendar.run(user, berlinOpening.plusSeconds(1))
        val next = calendar.active(user)!!
        assertEquals(date.plusDays(1), next.date)
        assertEquals("Europe/Berlin", next.zone.id)
        assertEquals(berlinOpening, next.openedAt)
    }

    @Test
    fun `eastward travel picks up the next day's existing food and preserves a skipped day's streak`() {
        listOf(
            Triple("Europe/Moscow", "Asia/Tokyo", "2026-11-18T21:00:00Z"),
            Triple("Pacific/Honolulu", "Pacific/Kiritimati", "2026-11-19T10:00:00Z"),
        ).forEach { (from, to, closing) ->
            val user = UUID.randomUUID()
            val date = LocalDate.parse("2026-11-18")
            val boundary = Instant.parse(closing)
            val nextDate = boundary.atZone(java.time.ZoneId.of(to)).toLocalDate()
            val calendar = ProgressCalendar(store, mapper, Clock.systemUTC())
            receive(user, "user.profile.updated", "user", revision = 1, data = mapOf(
                "sourceSeq" to 1, "timezone" to from, "baseline" to true, "hasAcceptedGoal" to false, "goalRevision" to 0,
            ))
            calculatedGoal(user)
            group(user, "user", 1, 2, "2026-11-18T11:00:00Z", "0/E100")
            calendar.run(user, boundary.minusSeconds(400))
            food(user, date.toString(), 1, 1, calories = "2000", protein = "100")
            food(user, nextDate.toString(), 2, 1, calories = "1900", protein = "100")
            group(user, "nutrition", 1, 2, boundary.minusSeconds(300).toString(), "0/E101")
            receive(user, "user.profile.updated", "user", revision = 3, data = mapOf(
                "sourceSeq" to 3, "timezone" to to, "baseline" to false, "hasAcceptedGoal" to true, "goalRevision" to 1,
            ))
            val through = if (nextDate > date.plusDays(1)) {
                receive(user, "user.goal_override.changed", "user", wire = 2, revision = 4, data = mapOf(
                    "sourceSeq" to 4, "localDate" to date.plusDays(1).toString(), "override" to "CHEAT_DAY",
                ))
                4L
            } else 3L
            group(user, "user", 3, through, boundary.minusSeconds(120).toString(), "0/E102")
            cut(user, "user", boundary, through, through, "0/E103")
            cut(user, "nutrition", boundary, 2, 2, "0/E104")
            val after = boundary.plusSeconds(1)
            calendar.run(user, after)
            calendar.run(user, after)
            assertEquals(nextDate, calendar.active(user)?.date)
            assertEquals(to, calendar.active(user)?.zone?.id)
            assertNull(calendar.confirmed(user, date))
            if (nextDate > date.plusDays(1)) {
                assertEquals("TRAVEL_SKIPPED", calendar.day(user, date.plusDays(1))?.state)
                assertNull(calendar.confirmed(user, date.plusDays(1)))
            }
            val readings = ProgressReads(store, calendar, Clock.fixed(after, java.time.ZoneOffset.UTC), mapper)
            if (nextDate > date.plusDays(1)) {
                val skipped = readings.day(user, date.plusDays(1))
                assertEquals(false, skipped["cheatDay"])
                assertNull(skipped["achievement"])
                assertNull(calendar.streak(user).first.confirmed)
            }
            val today = mapper.valueToTree<tools.jackson.databind.JsonNode>(readings.today(user))
            assertEquals("1900", today.path("facts").path("caloriesKcal").asString())
            assertEquals(2L, today.path("streak").path("current").asLong())
            assertEquals(0L, today.path("streak").path("confirmedBest").asLong())
            assertEquals(2L, today.path("streak").path("best").longValue())
        }
    }

    @Test
    fun `weight correction and tombstone restore the daily winner`() {
        val user = UUID.randomUUID()
        val first = UUID.fromString("7fffffff-0000-4000-8000-000000000000")
        val second = UUID.fromString("80000000-0000-4000-8000-000000000000")
        val day = LocalDate.parse("2026-11-18")
        val next = day.plusDays(1)
        val clock = Clock.systemUTC()
        val readings = ProgressReads(store, ProgressCalendar(store, mapper, clock), clock, mapper)
        fun weight(id: UUID, revision: Long, date: LocalDate, time: String, kg: String, source: String) =
            receive(user, "health.weight.changed", "health", wire = 2, revision = revision, data = mapOf(
                "measurementId" to id, "measurementLocalDate" to date.toString(), "measuredAt" to time,
                "valueKg" to kg.toBigDecimal(), "source" to source, "deleted" to false,
            ))
        fun weights(from: LocalDate = day, to: LocalDate = next) =
            mapper.valueToTree<tools.jackson.databind.JsonNode>(readings.weights(user, from, to))

        weight(first, 1, day, "2026-11-18T21:00:00Z", "72.00", "MANUAL")
        weight(second, 1, day, "2026-11-18T21:00:00Z", "71.25", "APPLE_HEALTH")
        assertEquals(second.toString(), weights().path("points").get(0).path("measurementId").asString())
        assertEquals("APPLE_HEALTH", weights().path("latestKnown").path("source").asString())
        assertTrue(weights().path("periodChangeKg").isNull)
        weight(second, 2, next, "2026-11-18T21:00:00Z", "71.25", "APPLE_HEALTH")
        assertEquals("-0.75", weights().path("periodChangeKg").asString())
        assertTrue(weights(day.minusDays(1), day.minusDays(1)).path("points").isEmpty)
        assertEquals(second.toString(), weights(day.minusDays(1), day.minusDays(1)).path("latestKnown").path("measurementId").asString())
        receive(user, "health.weight.changed", "health", wire = 2, revision = 3, data = mapOf(
            "measurementId" to second, "deleted" to true,
        ))
        assertEquals(1, weights().path("points").size())
        assertEquals(first.toString(), weights().path("latestKnown").path("measurementId").asString())
        assertTrue(weights().path("periodChangeKg").isNull)
    }

    @Test
    fun `hourly water moves reminder suppression without changing diary totals`() {
        val user = UUID.randomUUID()
        val date = "2026-11-18"
        val clock = Clock.fixed(Instant.parse("${date}T12:00:00Z"), java.time.ZoneOffset.UTC)
        val snapshots = ProgressNotificationSnapshots(store, mapper)
        val calendar = ProgressCalendar(store, mapper, clock, snapshots::emit)
        userBaseline(user)
        fun goal(seq: Long, ml: Int) = receive(user, "user.hydration_goal.changed", "user", revision = seq, data = mapOf(
            "sourceSeq" to seq, "revision" to seq - 2, "id" to UUID.randomUUID(), "effectiveFrom" to date, "targetMl" to ml,
        ))
        goal(3, 2000)
        group(user, "user", 1, 3, "${date}T09:00:00Z", "0/C100")
        val morning = "${date}T08:00:00Z"
        fun water(seq: Long, times: List<String>, volumes: List<Int>?) {
            val payload = mapOf(
                "localDate" to date, "sourceSeq" to seq, "totalMl" to (volumes?.sum() ?: 2200),
                "lastConsumedAt" to times.lastOrNull(), "hourlyConsumptionTimes" to times,
                "zoneProvenance" to if (times.isEmpty()) mapOf("state" to "EMPTY")
                    else mapOf("state" to "SINGLE", "timezone" to "Europe/Moscow"),
            )
            receive(user, "nutrition.water.changed", "nutrition", revision = seq,
                data = if (volumes == null) payload else payload + ("hourlyConsumptionMl" to volumes))
            group(user, "nutrition", seq, seq, "${date}T10:00:0${seq}Z", "0/C10$seq")
        }
        fun published() = store.jdbc.queryForObject(
            """SELECT (envelope->'payload'->'water')::text FROM outbox_events WHERE user_id=?
               AND subject='cookie.events.progress.day.updated.v2' ORDER BY (envelope->>'aggregate_version')::bigint DESC LIMIT 1""",
            String::class.java, user,
        )!!.let { mapper.readTree(it) }

        water(1, listOf(morning, "${date}T18:05:00Z", "${date}T18:50:00Z"), listOf(500, 1700))
        calendar.run(user)
        assertEquals(2200L, published().count("consumedMl"))
        assertEquals("${date}T18:05:00Z", published().path("reminderSuppressionFrom").stringValue())
        water(2, listOf(morning, "${date}T16:30:00Z"), listOf(500, 1700))
        calendar.run(user)
        assertEquals(2200L, published().count("consumedMl"))
        assertEquals("${date}T16:30:00Z", published().path("reminderSuppressionFrom").stringValue())
        goal(4, 500)
        group(user, "user", 4, 4, "${date}T11:00:00Z", "0/C110")
        calendar.run(user)
        assertEquals(morning, published().path("reminderSuppressionFrom").stringValue())
        water(3, emptyList(), emptyList())
        calendar.run(user)
        assertEquals(0L, published().count("consumedMl"))
        assertFalse(published().has("reminderSuppressionFrom"))
        water(4, listOf(morning), null)
        calendar.run(user)
        assertEquals(2200L, published().count("consumedMl"))
        assertFalse(published().has("reminderSuppressionFrom"))
    }

    @Test
    fun `hourly water rejects inconsistent volumes and times before recording a fact`() {
        val user = UUID.randomUUID()
        val first = "2026-11-18T07:00:00Z"
        val last = "2026-11-18T08:00:00Z"
        val payload = mapOf(
            "localDate" to "2026-11-18", "sourceSeq" to 1, "totalMl" to 500, "lastConsumedAt" to last,
            "hourlyConsumptionTimes" to listOf(first, last), "hourlyConsumptionMl" to listOf(200, 300),
            "zoneProvenance" to mapOf("state" to "SINGLE", "timezone" to "Europe/Moscow"),
        )
        for (invalid in listOf(
            "hourlyConsumptionMl" to listOf(500), "hourlyConsumptionMl" to listOf(100, 300),
            "hourlyConsumptionMl" to listOf(0, 500), "hourlyConsumptionMl" to listOf(200.5, 299.5),
            "hourlyConsumptionTimes" to listOf(last, first), "lastConsumedAt" to first,
            "hourlyConsumptionTimes" to listOf("2026-11-15T07:00:00Z", last),
            "hourlyConsumptionTimes" to listOf(first, "2026-11-18T07:10:00Z", "2026-11-18T07:20:00Z", last),
        )) {
            assertThrows(InvalidProgressEvent::class.java) {
                receive(user, "nutrition.water.changed", "nutrition", revision = 1, data = payload + invalid)
            }
        }
        assertEquals(0L, store.highEvidence(user, "nutrition"))
    }

    @Test
    fun `water target follows the effective date in the diary and notification across midnight`() {
        val user = UUID.randomUUID()
        val boundary = Instant.parse("2026-12-07T05:00:00Z")
        val newYork = "America/New_York"
        fun profile(seq: Long, zone: String) = receive(user, "user.profile.updated", "user", revision = seq, data = mapOf(
            "sourceSeq" to seq, "timezone" to zone, "baseline" to (seq == 1L), "hasAcceptedGoal" to false, "goalRevision" to 0,
        ))
        fun hydration(seq: Long, revision: Long, effective: String, ml: Int) =
            receive(user, "user.hydration_goal.changed", "user", revision = seq, data = mapOf(
                "sourceSeq" to seq, "revision" to revision, "id" to UUID.randomUUID(), "effectiveFrom" to effective, "targetMl" to ml,
            ))
        profile(1, newYork)
        group(user, "user", 1, 1, "2026-12-06T20:00:00Z", "0/A200")
        profile(2, "UTC")
        hydration(3, 1, "2026-12-07", 2000)
        hydration(4, 2, "2026-12-07", 2100)
        profile(5, newYork)
        hydration(6, 3, "2026-12-06", 2200)
        group(user, "user", 2, 6, "2026-12-07T01:00:00Z", "0/A201")

        fun publishedTarget(date: LocalDate) = store.jdbc.queryForObject(
            """SELECT (envelope->'payload'->'water'->>'targetMl')::bigint
                FROM outbox_events WHERE user_id=? AND subject='cookie.events.progress.day.updated.v2'
                AND envelope->'payload'->>'localDate'=? AND envelope->'payload'->>'timezone'=?
                ORDER BY (envelope->>'aggregate_version')::bigint DESC LIMIT 1""", Long::class.java, user, date.toString(), newYork,
        )
        fun assertTargets(now: Instant, date: LocalDate, target: Long): ProgressReads {
            val clock = Clock.fixed(now, java.time.ZoneOffset.UTC)
            val snapshots = ProgressNotificationSnapshots(store, mapper)
            val calendar = ProgressCalendar(store, mapper, clock, snapshots::emit)
            calendar.run(user)
            calendar.run(user)
            val reads = ProgressReads(store, calendar, clock, mapper)
            val today = mapper.valueToTree<tools.jackson.databind.JsonNode>(reads.today(user))
            val day = mapper.valueToTree<tools.jackson.databind.JsonNode>(reads.day(user, date))
            assertEquals(date.toString(), today.path("date").asString())
            assertEquals(target, day.path("goal").path("waterTargetMl").longValue())
            assertEquals(target, today.path("goal").path("waterTargetMl").longValue())
            assertEquals(target, publishedTarget(date))
            return reads
        }
        val previous = LocalDate.parse("2026-12-06")
        assertTargets(boundary.minusSeconds(1), previous, 2200)
        // The last write starts before midnight and commits exactly at the boundary.
        hydration(7, 4, "2026-12-06", 2300)
        group(user, "user", 7, 7, boundary.toString(), "0/A202")
        cut(user, "user", boundary, 6, 7, "0/A204")
        cut(user, "nutrition", boundary, 0, 0, "0/A203")
        val reads = assertTargets(boundary, previous.plusDays(1), 2100)
        val closed = mapper.valueToTree<tools.jackson.databind.JsonNode>(reads.day(user, previous))
        assertEquals(2200L, closed.path("goal").path("waterTargetMl").longValue())
        assertEquals(2200L, publishedTarget(previous))
    }

    @Test
    fun `new water decisions do not resurrect a later dated pre-travel choice`() {
        val user = UUID.randomUUID()
        val date = LocalDate.parse("2026-11-18")
        fun water(seq: Long, day: LocalDate, target: Int?, health: Boolean) {
            receive(user, "user.hydration_goal.changed", "user", revision = seq, data = mapOf(
                "sourceSeq" to seq, "id" to UUID.randomUUID(), "revision" to seq, "effectiveFrom" to day,
                "targetMl" to target, "healthOwned" to health))
        }
        water(1, date, 20000, false)
        water(2, date.plusDays(1), 2000, true)
        water(3, date, 1500, true)
        water(4, date, null, true)
        group(user, "user", 1, 4, "2026-11-18T10:00:00Z", "0/A118")
        val facts = store.history(user, "user.hydration_goal.changed").map { it.first }
        assertNull(facts.take(1).hydrationTarget(date))
        assertEquals(20000L, facts.hydrationTarget(date, 1))
        assertEquals(1500L, facts.hydrationTarget(date.plusDays(1), 3))
        assertNull(facts.hydrationTarget(date.plusDays(1)))
    }

    @Test
    fun `local midnight follows the opening timezone across daylight saving time`() {
        listOf(
            Triple("2026-03-08T05:00:00Z", "2026-03-09T04:00:00Z", 23L),
            Triple("2026-11-01T04:00:00Z", "2026-11-02T05:00:00Z", 25L),
        ).forEach { (start, end, hours) ->
            val user = UUID.randomUUID()
            val calendar = ProgressCalendar(store, mapper, Clock.systemUTC())
            receive(user, "user.profile.updated", "user", revision = 1, data = mapOf(
                "sourceSeq" to 1, "timezone" to "America/New_York", "baseline" to true, "hasAcceptedGoal" to false, "goalRevision" to 0,
            ))
            group(user, "user", 1, 1, start, "0/D100")
            calendar.run(user, Instant.parse(start))
            val day = calendar.active(user)!!
            assertEquals(Instant.parse(end), day.closesAt)
            assertEquals(hours, java.time.Duration.between(day.openedAt, day.closesAt).toHours())
        }
    }

    @Test
    fun `range statistics use metric coverage and show late facts separately from outcomes`() {
        val user = UUID.randomUUID()
        val beginning = LocalDate.parse("2026-11-12")
        val last = beginning.plusDays(6)
        val clock = Clock.fixed(Instant.parse("2026-11-20T00:00:00Z"), java.time.ZoneOffset.UTC)
        val reads = ProgressReads(store, ProgressCalendar(store, mapper, clock), clock, mapper)
        userBaseline(user)
        group(user, "user", 1, 2, "2026-11-12T00:00:00Z", "0/E100")
        for (date in beginning.datesUntil(last.plusDays(1))) {
            val start = date.atStartOfDay(java.time.ZoneOffset.UTC).toOffsetDateTime()
            store.jdbc.update("""INSERT INTO calendar_days(user_id,local_date,zone_id,state,opened_at,closes_at,profile_seq)
                VALUES (?,?,'UTC','CLOSED',?,?,1)""", user, date, start, start.plusDays(1))
            val cheat = date == last
            store.jdbc.update("""INSERT INTO day_results(user_id,local_date,outcome,cheat_day,credit,nutrition_before_seq,user_before_seq,facts)
                VALUES (?,?,?,?,?,0,2,'{}')""", user, date, if (cheat) "CHEAT_DAY_CREDIT" else "INSUFFICIENT_DATA", cheat, if (cheat) 1 else 0)
        }
        food(user, beginning.toString(), 1, 1, calories = "1800.000", protein = "80")
        food(user, beginning.plusDays(1).toString(), 2, 1, calories = "2100.000", protein = "100")
        food(user, last.toString(), 3, 1, calories = "2400.000")
        food(user, beginning.plusDays(2).toString(), 4, 1, calories = "0", hasFoodEntries = false)
        group(user, "nutrition", 1, 4, "2026-11-19T09:00:00Z", "0/E101")
        val result = mapper.valueToTree<tools.jackson.databind.JsonNode>(reads.range(user, beginning, last))
        val sum = result.path("summary")
        assertEquals(7, result.path("days").size())
        assertEquals(7, sum.path("closedDays").intValue())
        assertEquals(3, sum.path("closedFoodDays").intValue())
        assertEquals(1, sum.path("creditedDays").intValue())
        assertEquals("6300.000", sum.path("nutrients").path("caloriesKcal").path("sum").stringValue())
        assertEquals("2100.000", sum.path("nutrients").path("caloriesKcal").path("average").stringValue())
        assertEquals(2, sum.path("nutrients").path("proteinG").path("coveredDays").intValue())
        assertEquals("90.000", sum.path("nutrients").path("proteinG").path("average").stringValue())
        assertEquals(2, sum.path("macroComposition").path("commonDays").intValue())
        assertEquals("CHEAT_DAY_CREDIT", result.path("days")[6].path("achievement").path("outcome").stringValue())
        assertThrows(ProgressFailure::class.java) { reads.range(user, beginning, beginning.plusDays(366)) }
    }

    @Test
    fun `reads apply the first goal immediately and mixed zones retract the notification snapshot`() {
        val user = UUID.randomUUID()
        val date = LocalDate.parse("2026-11-18")
        val clock = Clock.fixed(Instant.parse("2026-11-18T20:00:00Z"), java.time.ZoneOffset.UTC)
        val snapshots = ProgressNotificationSnapshots(store, mapper)
        val calendar = ProgressCalendar(store, mapper, clock, snapshots::emit)
        val reads = ProgressReads(store, calendar, clock, mapper)
        receive(user, "user.profile.updated", "user", revision = 1, data = mapOf(
            "sourceSeq" to 1, "timezone" to "Europe/Moscow", "baseline" to true, "hasAcceptedGoal" to false, "goalRevision" to 0,
        ))
        group(user, "user", 1, 1, "2026-11-18T09:00:00Z", "0/F100")
        food(user, date.toString(), 1, 1, calories = "2000.000", protein = "100")
        group(user, "nutrition", 1, 1, "2026-11-18T10:00:00Z", "0/F101")
        calendar.run(user)
        calculatedGoal(user)
        group(user, "user", 2, 2, "2026-11-18T11:00:00Z", "0/F102")
        val displayed = mapper.valueToTree<tools.jackson.databind.JsonNode>(reads.day(user, date))
        assertEquals("MACROS_MET", displayed.path("achievement").path("outcome").stringValue())
        assertEquals(1L, displayed.path("streak").path("current").longValue())
        calendar.run(user)
        calendar.run(user)
        food(user, date.toString(), 2, 2, calories = "2400.000", protein = "100", mixed = true)
        group(user, "nutrition", 2, 2, "2026-11-18T12:00:00Z", "0/F103")
        calendar.run(user)
        val emitted = store.jdbc.query("""SELECT envelope::text FROM outbox_events WHERE user_id=? AND subject='cookie.events.progress.day.updated.v2'
            ORDER BY (envelope->>'aggregate_version')::bigint""", { row, _ -> mapper.readTree(row.getString(1)) }, user)
        assertEquals(listOf(1L, 2L, 3L), emitted.map { it.path("aggregate_version").longValue() })
        assertTrue(emitted[1].path("payload").path("calories").path("consumed").isNumber)
        assertTrue(emitted[2].path("payload").path("calories").path("consumed").isNull)
        assertEquals("Europe/Moscow", emitted[2].path("payload").path("timezone").stringValue())
    }

    @Test
    fun `empty meals retract calories while a logged zero remains known`() {
        val user = UUID.randomUUID()
        val date = LocalDate.parse("2026-11-18")
        val clock = Clock.fixed(Instant.parse("2026-11-18T17:00:00Z"), java.time.ZoneOffset.UTC)
        val snapshots = ProgressNotificationSnapshots(store, mapper)
        val calendar = ProgressCalendar(store, mapper, clock, snapshots::emit)
        val reads = ProgressReads(store, calendar, clock, mapper)
        userBaseline(user)
        group(user, "user", 1, 2, "2026-11-18T09:00:00Z", "0/B100")
        fun consumed() = store.jdbc.queryForObject(
            "SELECT payload::text FROM notification_versions WHERE user_id=? AND local_date=?",
            String::class.java, user, date,
        )!!.let { mapper.readTree(it).path("calories").path("consumed") }
        fun outcome() = mapper.valueToTree<tools.jackson.databind.JsonNode>(reads.day(user, date))
            .path("achievement").path("outcome").stringValue()

        food(user, date.toString(), 1, 1, calories = "0", protein = "0")
        group(user, "nutrition", 1, 1, "2026-11-18T10:00:00Z", "0/B101")
        calendar.run(user)
        assertTrue(consumed().isNumber)
        assertEquals(0, consumed().decimalValue().signum())
        assertEquals("OUT_OF_TARGET", outcome())
        food(user, date.toString(), 2, 2, calories = "0", protein = "0", hasFoodEntries = false)
        group(user, "nutrition", 2, 2, "2026-11-18T11:00:00Z", "0/B102")
        calendar.run(user)
        assertTrue(consumed().isNull)
        assertEquals("INSUFFICIENT_DATA", outcome())
    }

    @Test
    fun `Health pause wins before the calendar relay and survives replay water changes and deletion`() {
        val user = UUID.randomUUID()
        val date = LocalDate.parse("2026-11-18")
        val clock = Clock.fixed(Instant.parse("2026-11-18T18:00:00Z"), java.time.ZoneOffset.UTC)
        val calendar = ProgressCalendar(store, mapper, clock, ProgressNotificationSnapshots(store, mapper)::emit)
        val reads = ProgressReads(store, calendar, clock, mapper)
        fun view() = mapper.valueToTree<tools.jackson.databind.JsonNode>(reads.today(user))
        userBaseline(user)
        group(user, "user", 1, 2, "2026-11-18T09:00:00Z", "0/A110")
        food(user, date.toString(), 1, 1, calories = "2000", protein = "100")
        group(user, "nutrition", 1, 1, "2026-11-18T10:00:00Z", "0/A111")
        calendar.run(user)
        assertEquals("MACROS_MET", view().path("achievement").string("outcome"))
        assertEquals("75", reads.weights(user, date, date)["targetWeightKg"])
        assertTrue(view().path("goal").path("caloriesKcal").bool("withinBounds"))
        val paused = mapOf("id" to UUID.randomUUID(), "revision" to 2, "effectiveFrom" to date,
            "outcome" to "PAUSED", "reason" to "VERIFY_WEIGHT")
        val event = UUID.randomUUID()
        fun pause() = receive(user, "health.goal.changed", "health", revision = 2, id = event,
            data = mapOf("nutritionGoalVersion" to paused))
        pause()
        pause()
        val hydration = mapOf("id" to UUID.randomUUID(), "revision" to 1, "effectiveFrom" to date, "targetMl" to null)
        receive(user, "health.goal.changed", "health", revision = 3, data = mapOf("hydrationGoalVersion" to hydration))
        receive(user, "health.goal.changed", "health", revision = 1, data = mapOf("nutritionGoalVersion" to
            (paused + mapOf("revision" to 1, "outcome" to "NO_CALORIE_GOAL"))))
        calendar.run(user)
        assertEquals("PAUSED", view().path("goal").string("state"))
        assertNull(reads.weights(user, date, date)["targetWeightKg"])
        assertEquals("NOT_APPLICABLE", view().path("achievement").string("outcome"))
        assertEquals("2000", view().path("facts").string("caloriesKcal"))
        val warnings = mapper.readTree(store.jdbc.queryForObject(
            "SELECT payload::text FROM notification_versions WHERE user_id=?", String::class.java, user)).path("calories")
        assertTrue(warnings.path("low").isNull && warnings.path("high").isNull)
        receive(user, "user.goal.changed", "user", wire = 2, revision = 3, data = mapOf(
            "sourceSeq" to 3, "nutritionGoalVersion" to paused))
        receive(user, "user.hydration_goal.changed", "user", revision = 4, data = hydration + ("sourceSeq" to 4))
        group(user, "user", 3, 4, "2026-11-18T15:00:00Z", "0/A112")
        val boundary = Instant.parse("2026-11-18T21:00:00Z")
        cut(user, "nutrition", boundary, 1, 1, "0/A113")
        cut(user, "user", boundary, 4, 4, "0/A114")
        calendar.run(user, boundary)
        assertEquals("NOT_APPLICABLE", view().path("achievement").string("outcome"))
        assertEquals(3L, calendar.day(user, date)?.goalSequence)
        receive(user, "account.deletion.requested", "identity", data = mapOf(
            "accountId" to user, "deletionRequestId" to UUID.randomUUID(), "requestedAt" to boundary))
        receive(user, "health.goal.changed", "health", revision = 4, data = mapOf("nutritionGoalVersion" to paused))
        assertNull(store.latest(user, "health.goal.changed", user.toString()))
        assertThrows(ProgressFailure::class.java) { view() }
    }

    @Test
    fun `manual Health point reports a signed difference without grading or calorie bounds`() {
        val user = UUID.randomUUID()
        val date = LocalDate.parse("2026-11-18")
        val clock = Clock.fixed(Instant.parse("2026-11-18T18:00:00Z"), java.time.ZoneOffset.UTC)
        val calendar = ProgressCalendar(store, mapper, clock, ProgressNotificationSnapshots(store, mapper)::emit)
        receive(user, "user.profile.updated", "user", revision = 1, data = mapOf(
            "sourceSeq" to 1, "timezone" to "Europe/Moscow", "baseline" to true, "hasAcceptedGoal" to false, "goalRevision" to 0))
        fun point(value: Int) = mapOf("kind" to "POINT", "center" to value)
        val target = mapOf("id" to UUID.randomUUID(), "revision" to 1, "effectiveFrom" to date,
            "outcome" to "CALCULATED", "source" to "MANUAL", "personalOnly" to true,
            "calories" to point(2200), "proteinG" to point(150), "fatG" to point(80), "carbsG" to point(220))
        receive(user, "health.goal.changed", "health", revision = 1, data = mapOf("nutritionGoalVersion" to target))
        receive(user, "user.goal.changed", "user", wire = 2, revision = 2,
            data = mapOf("sourceSeq" to 2, "nutritionGoalVersion" to target))
        group(user, "user", 1, 2, "2026-11-18T09:00:00Z", "0/A115")
        food(user, date.toString(), 1, 1, calories = "2243", protein = "100")
        group(user, "nutrition", 1, 1, "2026-11-18T10:00:00Z", "0/A116")
        calendar.run(user)
        val reads = ProgressReads(store, calendar, clock, mapper)
        val row = mapper.valueToTree<tools.jackson.databind.JsonNode>(reads.today(user))
        assertEquals("43", row.path("goal").path("caloriesKcal").string("difference"))
        assertEquals("-50", row.path("goal").path("proteinG").string("difference"))
        assertEquals("NOT_APPLICABLE", row.path("achievement").string("outcome"))
        assertTrue(row.path("goal").bool("personalOnly"))
        val warnings = mapper.readTree(store.jdbc.queryForObject(
            "SELECT payload::text FROM notification_versions WHERE user_id=?", String::class.java, user)).path("calories")
        assertTrue(warnings.path("low").isNull && warnings.path("high").isNull)
    }

    @Test
    fun `the diary follows v3 food presence and moves atomically with a retractable record`() {
        val user = UUID.randomUUID()
        val date = LocalDate.parse("2026-11-18")
        val end = Instant.parse("2026-11-18T21:00:00Z")
        val clock = Clock.fixed(end.plusSeconds(600), java.time.ZoneOffset.UTC)
        val calendar = ProgressCalendar(store, mapper, clock, ProgressNotificationSnapshots(store, mapper)::emit)
        val reads = ProgressReads(store, calendar, clock, mapper)
        fun view(date: LocalDate) = mapper.valueToTree<tools.jackson.databind.JsonNode>(reads.day(user, date))
        receive(user, "user.profile.updated", "user", revision = 1, data = mapOf(
            "sourceSeq" to 1, "timezone" to "Europe/Moscow", "baseline" to true, "hasAcceptedGoal" to false, "goalRevision" to 0,
        ))
        group(user, "user", 1, 1, "2026-11-18T09:00:00Z", "0/A000")
        store.jdbc.update("UPDATE progress_accounts SET confirmed_streak=7,confirmed_best=7 WHERE user_id=?", user)
        calendar.run(user, end.minusSeconds(500))
        fun today() = mapper.valueToTree<tools.jackson.databind.JsonNode>(reads.today(user))
        val before = ProgressReads(store, calendar, Clock.fixed(end.minusSeconds(1), java.time.ZoneOffset.UTC), mapper)
        fun current() = mapper.valueToTree<tools.jackson.databind.JsonNode>(before.today(user)).path("streak").path("current").longValue()
        val states = mutableListOf(current())
        for ((i, present) in listOf(true, true, true, false, true).withIndex()) {
            val seq = i + 1L
            val eventId = UUID.randomUUID()
            repeat(2) { food(user, date.toString(), seq, seq, id = eventId, calories = "0", hasFoodEntries = present) }
            group(user, "nutrition", seq, seq, end.minusSeconds(100 - seq).toString(), "0/A00$seq")
            states += current()
        }
        assertEquals(listOf(7L, 8L, 8L, 8L, 7L, 8L), states)
        cut(user, "user", end, 1, 1, "0/A009")
        cut(user, "nutrition", end, 5, 5, "0/A010", 5)
        repeat(2) { calendar.run(user) }
        assertEquals(8L, today().path("streak").path("current").longValue())
        assertEquals("NOT_APPLICABLE", view(date).path("achievement").string("outcome"))
        val next = date.plusDays(1).toString()
        group(user, "nutrition", 6, 7, end.plusSeconds(2).toString(), "0/A011")
        food(user, next, 7, 1, calories = "0")
        assertEquals("AWAITING_SOURCE", today().path("streak").string("state"))
        assertTrue(today().path("streak").path("current").isNull)
        food(user, date.toString(), 6, 6, calories = "0", hasFoodEntries = false)
        fun checkStreak(length: Long, best: Long) {
            val row = today().path("streak")
            assertEquals(length, row.path("current").longValue())
            assertEquals(best, row.path("best").longValue())
            assertEquals(7L, row.path("confirmedBest").longValue())
        }
        checkStreak(1, 7)
        calendar.run(user)
        fun version() = store.jdbc.queryForObject("SELECT version FROM notification_versions WHERE user_id=? AND local_date=?",
            Long::class.java, user, date.plusDays(1))
        val initial = version()
        for ((i, present) in listOf(true, false, true).withIndex()) {
            val seq = i + 8L
            fun snapshot() = food(user, date.toString(), seq, seq - 1, calories = "0", hasFoodEntries = present)
            fun commit() = group(user, "nutrition", seq, seq, end.plusSeconds(seq).toString(), "0/A1$seq")
            if (present) snapshot() else commit()
            calendar.run(user)
            assertEquals(initial, version(), "a pending earlier snapshot must not clear today's reminders")
            if (present) commit() else snapshot()
            calendar.run(user)
            if (present) checkStreak(9, 9) else checkStreak(1, 7)
            assertEquals(initial, version(), "yesterday's edit must not republish today's reminders")
        }
        assertEquals(8L, view(date).path("achievement").path("streakAfter").longValue())
        assertEquals(8L, today().path("achievement").path("streakBefore").longValue())
    }

    @Test
    fun `14 skips 15 and only opening 17 seals 14 after the complete admitted prefix`() {
        val user = UUID.randomUUID()
        val day = LocalDate.parse("2026-11-14")
        val second = Instant.parse("2026-11-15T10:00:00Z")
        val third = second.plusSeconds(86400)
        val clock = Clock.fixed(third.plusSeconds(60), java.time.ZoneOffset.UTC)
        val calendar = ProgressCalendar(store, mapper, clock)
        val reads = ProgressReads(store, calendar, clock, mapper)
        fun today() = mapper.valueToTree<tools.jackson.databind.JsonNode>(reads.today(user))
        fun profile(seq: Long, zone: String) = receive(user, "user.profile.updated", "user", revision = seq, data = mapOf(
            "sourceSeq" to seq, "timezone" to zone, "baseline" to (seq == 1L), "hasAcceptedGoal" to false, "goalRevision" to 0,
        ))
        profile(1, "Pacific/Honolulu")
        group(user, "user", 1, 1, "2026-11-14T11:00:00Z", "0/B001")
        calendar.run(user, second.minusSeconds(600))
        profile(2, "Pacific/Kiritimati")
        group(user, "user", 2, 2, second.minusSeconds(1).toString(), "0/B002")
        cut(user, "user", second, 2, 2, "0/B003")
        cut(user, "nutrition", second, 0, 0, "0/B004", 1)
        repeat(2) { calendar.run(user, second.plusSeconds(1)) }
        assertEquals("TRAVEL_SKIPPED", calendar.day(user, day.plusDays(1))?.state)
        assertEquals(day.plusDays(2), calendar.active(user)?.date)
        assertNull(calendar.confirmed(user, day))
        assertEquals(1L, store.highEvidence(user, "nutrition"))
        assertEquals(0L, store.cursor(user, "nutrition"))
        food(user, day.toString(), 1, 1, calories = "0", mixed = true)
        group(user, "nutrition", 1, 1, second.plusSeconds(30).toString(), "0/B003")
        val view = ProgressReads(store, calendar, Clock.fixed(second.plusSeconds(60), java.time.ZoneOffset.UTC), mapper)
        val row = mapper.valueToTree<tools.jackson.databind.JsonNode>(view.today(user))
        assertEquals(0L, row.path("facts").path("mealCount").longValue())
        assertEquals(1L, row.path("streak").path("current").longValue())
        assertEquals(0, row.path("streak").path("provisionalCredit").intValue())
        cut(user, "user", third, 2, 2, "0/B006")
        // A legacy cut is sufficient to close 16, never to settle 14.
        cut(user, "nutrition", third, 1, 1, "0/B009")
        repeat(2) { calendar.run(user) }
        assertEquals(day.plusDays(3), calendar.active(user)?.date)
        assertNull(calendar.confirmed(user, day))
        repeat(2) { cut(user, "nutrition", third, 1, 1, "0/B009", 3) }
        calendar.run(user)
        assertEquals("AWAITING_SOURCE", today().path("streak").string("state"))
        assertTrue(store.jdbc.queryForObject("""SELECT EXISTS(SELECT FROM outbox_events WHERE user_id=?
            AND subject='cookie.events.progress.nutrition_replay.requested.v1'
            AND envelope->'payload'->>'lastSeq'='3')""", Boolean::class.java, user)!!)
        // The last move was admitted before 17 opened, committed after, delivered in reverse.
        group(user, "nutrition", 2, 3, third.plusMillis(2).toString(), "0/B008")
        food(user, day.plusDays(2).toString(), 3, 1, calories = "0")
        calendar.run(user)
        assertNull(calendar.confirmed(user, day))
        food(user, day.toString(), 2, 2, calories = "0", hasFoodEntries = false)
        repeat(2) { calendar.run(user) }
        val final = calendar.confirmed(user, day)!!
        assertEquals(0, final.result.credit)
        assertEquals(0L, final.after)
        assertEquals(day, calendar.streak(user).second)
        assertEquals(1L, today().path("streak").path("current").longValue())
        assertEquals(0, today().path("streak").path("provisionalCredit").intValue())
        assertEquals("FINAL", mapper.valueToTree<tools.jackson.databind.JsonNode>(reads.day(user, day)).path("achievement").string("stage"))
        food(user, day.toString(), 4, 3, calories = "50")
        group(user, "nutrition", 4, 4, third.plusSeconds(10).toString(), "0/B010")
        calendar.run(user)
        assertEquals(final, calendar.confirmed(user, day))
        assertThrows(DataAccessException::class.java) {
            store.jdbc.update("UPDATE diary_fences SET marker_seq=4 WHERE user_id=?", user)
        }
        receive(user, "account.deletion.requested", "identity", data = mapOf(
            "accountId" to user, "deletionRequestId" to UUID.randomUUID(), "requestedAt" to third.plusSeconds(100)))
        cut(user, "nutrition", third, 1, 1, "0/B009", 3)
        assertNull(store.marker(user, third))
        assertNull(calendar.confirmed(user, day))
        assertTrue(calendar.pending(user, day, day.plusDays(3)).isEmpty())
    }

    private fun userBaseline(user: UUID) {
        receive(user, "user.profile.updated", "user", revision = 1, data = mapOf(
            "sourceSeq" to 1, "timezone" to "Europe/Moscow", "baseline" to true, "hasAcceptedGoal" to false, "goalRevision" to 0,
        ))
        calculatedGoal(user)
    }

    private fun calculatedGoal(user: UUID) {
        fun band(low: Int, high: Int) = mapOf("kind" to "RANGE", "low" to low, "high" to high)
        receive(user, "user.goal.changed", "user", wire = 2, revision = 2, data = mapOf(
            "sourceSeq" to 2,
            "nutritionGoalVersion" to mapOf("id" to UUID.randomUUID(), "revision" to 1,
                "outcome" to "CALCULATED", "effectiveFrom" to "2026-11-18",
                "targetWeightKg" to 75, "calories" to band(1800, 2200), "proteinG" to band(90, 120), "fatG" to band(8, 15), "carbsG" to band(10, 20)),
        ))
    }

    private fun group(user: UUID, owner: String, first: Long, last: Long, at: String, lsn: String) {
        receive(user, "$owner.progress_commit.recorded", owner,
            data = mapOf("firstSeq" to first, "lastSeq" to last, "committedAt" to at, "endLsn" to lsn))
    }

    private fun cut(user: UUID, owner: String, at: Instant, before: Long, through: Long, lsn: String, marker: Long? = null) {
        val fields = mapOf("boundary" to at.toString(), "beforeSeq" to before, "throughSeq" to through, "endLsn" to lsn)
        receive(user, "$owner.progress_cut.confirmed", owner,
            data = if (marker == null) fields else fields + ("markerSeq" to marker))
    }

    private fun food(
        user: UUID, day: String, seq: Long, revision: Long, id: UUID = UUID.randomUUID(),
        calories: String = "9000000000000.001", protein: String? = null, mixed: Boolean = false, hasFoodEntries: Boolean = true,
    ) {
        receive(user, "nutrition.day.changed", "nutrition", wire = 3, revision = revision, id = id, data = mapOf(
            "localDate" to day, "mealCount" to 1, "sourceSeq" to seq, "hasFoodEntries" to hasFoodEntries,
            "zoneProvenance" to when {
                !hasFoodEntries -> mapOf("state" to "EMPTY")
                mixed -> mapOf("state" to "MIXED")
                else -> mapOf("state" to "SINGLE", "timezone" to "Europe/Moscow")
            },
            "nutritionTotals" to mapOf("calories" to calories.toBigDecimal(), "proteinG" to protein?.toBigDecimal(),
                "fatG" to if (hasFoodEntries) 10 else 0, "carbsG" to if (hasFoodEntries) 15 else 0, "fiberG" to null),
        ))
    }

    @Test fun conditionalOverrideRequiresEarlierCommitInBothOrders() {
        val deadline = Instant.parse("2026-12-10T00:00:00Z")
        for (first in listOf(false, true)) for (delta in listOf(-1L, 0L, 1L)) {
            val user = UUID.randomUUID()
            fun evidence() = group(user, "user", 1, 1, deadline.plusSeconds(delta).toString(), "1/1")
            if (first) evidence()
            receive(user, "user.goal_override.changed", "user", wire = 3, revision = 2,
                data = mapOf("localDate" to "2026-12-09", "changeId" to UUID.randomUUID(), "sourceSeq" to 1,
                    "validBefore" to deadline.toString(), "previousOverride" to "CHEAT_DAY", "override" to null))
            if (!first) {
                assertNull(store.latest(user, "user.goal_override.changed", "2026-12-09"))
                evidence()
            }
            val effective = store.latest(user, "user.goal_override.changed", "2026-12-09")!!
            assertEquals(delta < 0, effective.payload.path("override").isNull)
            assertEquals(1L, store.cursor(user, "user"))
        }
    }

    private fun receive(
        user: UUID, type: String, producer: String, wire: Int = 1, revision: Long? = null, id: UUID = UUID.randomUUID(),
        data: Map<String, Any?>,
    ) {
        val (aggregate, key) = when (type) {
            "account.deletion.requested" -> "account" to user.toString()
            "nutrition.day.changed" -> "nutrition_day" to "$user:${data.getValue("localDate")}"
            "nutrition.water.changed" -> "water_day" to "$user:${data.getValue("localDate")}"
            "health.weight.changed" -> "weight_measurement" to data.getValue("measurementId").toString()
            "health.connection_summary.changed" -> "health_connections" to user.toString()
            "health.goal.changed" -> "health_goal" to user.toString()
            "user.profile.updated", "user.goal.changed", "user.goal_override.changed", "user.hydration_goal.changed" -> "user" to user.toString()
            else -> "progress_source" to user.toString()
        }
        val envelope = mapper.writeValueAsBytes(mapOf(
            "event_id" to id, "event_type" to type, "event_version" to wire, "occurred_at" to Instant.now().toString(),
            "producer" to producer, "aggregate_type" to aggregate,
            "aggregate_id" to key, "aggregate_version" to revision, "payload" to data + ("userId" to user),
        ))
        inbox.receive("cookie.events.$type.v$wire", envelope)
    }

    companion object {
        @Container @JvmStatic val postgres = PostgreSQLContainer("postgres:18-alpine")
    }
}
