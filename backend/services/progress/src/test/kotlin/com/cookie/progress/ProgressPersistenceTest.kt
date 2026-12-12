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

    @BeforeAll
    fun migrate() {
        val source = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
        JdbcTemplate(source).execute("CREATE ROLE progress_app LOGIN PASSWORD 'local-integration'")
        Flyway.configure().dataSource(source).load().migrate()
        val runtime = DriverManagerDataSource(postgres.jdbcUrl, "progress_app", "local-integration")
        store = ProgressStore(JdbcTemplate(runtime), TransactionTemplate(DataSourceTransactionManager(runtime)), mapper)
        inbox = ProgressInbox(store, mapper)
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
        val result = calendar.confirmed(user, date)!!
        assertEquals("MACROS_MET", result.result.outcome.name)
        assertEquals(1L, result.after)
        assertEquals("2490.000", store.latest(user, "nutrition.day.changed", date.toString()).food().calories!!.toPlainString())
        assertEquals("2000.000", result.facts.path("nutritionTotals").quantity("calories")!!.toPlainString())
        calendar.run(user, boundary.plusSeconds(7))
        assertEquals(1L, calendar.streak(user).first.best)
        assertEquals(date.plusDays(1), calendar.active(user)?.date)
        assertEquals(1L, calendar.confirmed(user, date)?.after)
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
            group(user, "user", 3, 3, boundary.minusSeconds(120).toString(), "0/E102")
            cut(user, "user", boundary, 3, 3, "0/E103")
            cut(user, "nutrition", boundary, 2, 2, "0/E104")
            val after = boundary.plusSeconds(1)
            calendar.run(user, after)
            calendar.run(user, after)
            assertEquals(nextDate, calendar.active(user)?.date)
            assertEquals(to, calendar.active(user)?.zone?.id)
            assertEquals(1L, calendar.confirmed(user, date)?.after)
            if (nextDate > date.plusDays(1)) {
                assertEquals("TRAVEL_SKIPPED", calendar.day(user, date.plusDays(1))?.state)
                assertNull(calendar.confirmed(user, date.plusDays(1)))
            }
            val readings = ProgressReads(store, calendar, Clock.fixed(after, java.time.ZoneOffset.UTC), mapper)
            val today = mapper.valueToTree<tools.jackson.databind.JsonNode>(readings.today(user))
            assertEquals("1900", today.path("facts").path("caloriesKcal").asString())
            assertEquals(2L, today.path("streak").path("current").asLong())
            assertEquals(1L, today.path("streak").path("confirmedBest").asLong())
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
    fun `a profile update without the initial baseline cannot certify absence of a goal`() {
        val user = UUID.randomUUID()
        val date = LocalDate.parse("2026-11-18")
        val end = Instant.parse("2026-11-18T21:00:00Z")
        val clock = Clock.fixed(end.minusSeconds(1), java.time.ZoneOffset.UTC)
        val calendar = ProgressCalendar(store, mapper, clock)
        val reads = ProgressReads(store, calendar, clock, mapper)
        receive(user, "user.profile.updated", "user", revision = 5, data = mapOf(
            "sourceSeq" to 1, "timezone" to "Europe/Moscow", "baseline" to false, "hasAcceptedGoal" to true, "goalRevision" to 1,
        ))
        group(user, "user", 1, 1, "2026-11-18T09:00:00Z", "0/A110")
        calendar.run(user)
        val row = mapper.valueToTree<tools.jackson.databind.JsonNode>(reads.day(user, date))
        cut(user, "nutrition", end, 0, 0, "0/A111")
        cut(user, "user", end, 1, 1, "0/A112")
        calendar.run(user, end)
        assertAll(
            { assertNull(calendar.confirmed(user, date)) },
            { assertEquals("AWAITING_SOURCE", row.path("projectionState").stringValue()) },
            { assertEquals("UNKNOWN", row.path("goal").path("state").stringValue()) },
            { assertTrue(row.path("achievement").isNull) },
        )
    }

    @Test
    fun `today is pending while waiting for the calendar and for a missing goal`() {
        val user = UUID.randomUUID()
        val date = LocalDate.parse("2026-11-18")
        val clock = Clock.fixed(Instant.parse("2026-11-18T12:00:00Z"), java.time.ZoneOffset.UTC)
        val calendar = ProgressCalendar(store, mapper, clock)
        val reads = ProgressReads(store, calendar, clock, mapper)
        fun today() = mapper.valueToTree<tools.jackson.databind.JsonNode>(reads.today(user))
        receive(user, "user.profile.updated", "user", revision = 1, data = mapOf(
            "sourceSeq" to 1, "timezone" to "Europe/Moscow", "baseline" to true, "hasAcceptedGoal" to false, "goalRevision" to 0,
        ))
        group(user, "user", 1, 1, "2026-11-18T09:00:00Z", "0/A120")
        val waiting = today()
        assertEquals(reads.day(user, date), (reads.range(user, date, date)["days"] as List<*>).single())
        calendar.run(user)
        assertEquals("NO_CALORIE_GOAL", today().path("goal").path("state").stringValue())
        group(user, "user", 2, 2, "2026-11-18T11:00:00Z", "0/A121")
        val missing = today()
        calculatedGoal(user)
        assertEquals("CALCULATED", today().path("goal").path("state").stringValue())
        assertAll(
            { assertEquals("AWAITING_SOURCE", waiting.path("calendar").path("state").stringValue()) },
            { assertEquals("AWAITING_SOURCE", waiting.path("projectionState").stringValue()) },
            { assertEquals("AWAITING_SOURCE", waiting.path("streak").path("state").stringValue()) },
            { assertEquals("UNKNOWN", missing.path("goal").path("state").stringValue()) },
        )
    }

    @Test
    fun `a cut alone proves a missing prefix and starts bounded replay`() {
        val user = UUID.randomUUID()
        val clock = Clock.fixed(Instant.parse("2026-11-18T12:00:00Z"), java.time.ZoneOffset.UTC)
        val calendar = ProgressCalendar(store, mapper, clock)
        userBaseline(user)
        group(user, "user", 1, 2, "2026-11-18T09:00:00Z", "0/A130")
        cut(user, "nutrition", clock.instant().minusSeconds(1), 66, 67, "0/A131")
        repeat(2) { calendar.run(user) }
        val row = ProgressReads(store, calendar, clock, mapper).today(user)
        assertEquals("AWAITING_SOURCE", row["projectionState"])
        assertEquals(1, store.jdbc.queryForObject("""SELECT count(*) FROM outbox_events WHERE user_id=?
            AND subject='cookie.events.progress.nutrition_replay.requested.v1'
            AND envelope->'payload'->>'firstSeq'='1' AND envelope->'payload'->>'lastSeq'='64'""", Int::class.java, user))
    }

    @Test
    fun `legacy water may omit volumes but must still be consistent`() {
        val user = UUID.randomUUID()
        val last = "2026-11-18T08:00:00Z"
        val payload = mapOf(
            "localDate" to "2026-11-18", "sourceSeq" to 1, "totalMl" to 500, "lastConsumedAt" to last,
            "zoneProvenance" to mapOf("state" to "SINGLE", "timezone" to "Europe/Moscow"),
        )
        for (invalid in listOf(
            "hourlyConsumptionTimes" to listOf(last, last), "hourlyConsumptionTimes" to emptyList<String>(),
            "lastConsumedAt" to "2026-11-18T21:01:00Z", "zoneProvenance" to mapOf("state" to "EMPTY"), "totalMl" to 0,
        )) {
            assertThrows(InvalidProgressEvent::class.java) {
                receive(user, "nutrition.water.changed", "nutrition", revision = 1, data = payload + invalid)
            }
        }
        receive(user, "nutrition.water.changed", "nutrition", revision = 1, data = payload)
        group(user, "nutrition", 1, 1, last, "0/A140")
        assertEquals(1L, store.cursor(user, "nutrition"))
    }

    @Test
    fun `calendar rolls back a failed account and continues with another due account`() {
        val bad = UUID.randomUUID()
        val healthy = UUID.randomUUID()
        val clock = Clock.fixed(Instant.parse("2026-11-18T12:00:00Z"), java.time.ZoneOffset.UTC)
        val calendar = ProgressCalendar(store, mapper, clock) { user, _, _ ->
            if (user == bad) throw org.springframework.dao.DataIntegrityViolationException("fixture")
        }
        for (user in listOf(bad, healthy)) {
            userBaseline(user)
            group(user, "user", 1, 2, "2026-11-18T09:00:00Z", "0/A150")
            store.jdbc.update("UPDATE progress_accounts SET next_due_at=? WHERE user_id=?",
                clock.instant().minusSeconds(if (user == bad) 20 else 10).sqlTime(), user)
        }
        calendar.work()
        assertNull(calendar.active(bad))
        assertEquals("OPEN", calendar.active(healthy)?.state)
        assertTrue(store.jdbc.queryForObject("SELECT next_due_at>? FROM progress_accounts WHERE user_id=?",
            Boolean::class.java, clock.instant().sqlTime(), bad)!!)
    }

    @Test
    fun `replay authenticates both envelopes and redelivers the original exactly once`() {
        val user = UUID.randomUUID()
        val at = "2026-11-18T10:00:00Z"
        val originalId = UUID.randomUUID()
        val fact = mapOf(
            "event_id" to originalId, "event_type" to "user.profile.updated", "event_version" to 1,
            "occurred_at" to at, "producer" to "user", "aggregate_type" to "user", "aggregate_id" to user,
            "aggregate_version" to 1, "payload" to mapOf("userId" to user, "sourceSeq" to 1, "timezone" to "UTC",
                "baseline" to true, "hasAcceptedGoal" to false, "goalRevision" to 0),
        )
        val replay = mapOf(
            "event_id" to UUID.randomUUID(), "event_type" to "user.progress_fact.replayed", "event_version" to 1,
            "occurred_at" to at, "producer" to "user", "aggregate_type" to "user", "aggregate_id" to user,
            "payload" to mapOf("userId" to user, "event" to fact),
        )
        fun deliver(event: Map<String, Any>) =
            inbox.receive("cookie.events.user.progress_fact.replayed.v1", mapper.writeValueAsBytes(event))
        group(user, "user", 1, 1, at, "0/A170")
        assertThrows(InvalidProgressEvent::class.java) { deliver(replay - "aggregate_type") }
        assertThrows(InvalidProgressEvent::class.java) {
            deliver(replay + mapOf("event_id" to originalId, "aggregate_id" to UUID.randomUUID()))
        }
        assertThrows(InvalidProgressEvent::class.java) {
            deliver(replay + ("payload" to mapOf("userId" to UUID.randomUUID(), "event" to fact)))
        }
        assertEquals(0L, store.cursor(user, "user"))
        deliver(replay)
        deliver(replay + ("event_id" to UUID.randomUUID()))
        inbox.receive("cookie.events.user.profile.updated.v1", mapper.writeValueAsBytes(fact))
        assertEquals(1L, store.cursor(user, "user"))
        assertEquals(1, store.history(user, "user.profile.updated").size)
    }

    @Test
    fun `account reader serializes an update and erasure without blocking a second account`() {
        val user = UUID.randomUUID()
        val other = UUID.randomUUID()
        val clock = Clock.fixed(Instant.parse("2026-11-18T12:00:00Z"), java.time.ZoneOffset.UTC)
        val calendar = ProgressCalendar(store, mapper, clock)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val reads = ProgressReads(store, calendar, clock, mapper) {
            entered.countDown()
            check(release.await(20, java.util.concurrent.TimeUnit.SECONDS))
        }
        userBaseline(user)
        group(user, "user", 1, 2, "2026-11-18T09:00:00Z", "0/A180")
        calendar.run(user)
        java.util.concurrent.Executors.newFixedThreadPool(3).use { pool ->
            val reader = pool.submit<Map<String, Any?>> { reads.today(user) }
            try {
                assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
                val update = pool.submit { food(user, "2026-11-18", 1, 1) }
                val deletion = pool.submit {
                    receive(user, "account.deletion.requested", "identity", data = mapOf(
                        "accountId" to user, "deletionRequestId" to UUID.randomUUID(), "requestedAt" to clock.instant().toString(),
                    ))
                }
                org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).until {
                    store.jdbc.queryForObject("""SELECT count(*) FROM pg_locks WHERE locktype='advisory' AND NOT granted
                        AND database=(SELECT oid FROM pg_database WHERE datname=current_database())""", Int::class.java) == 2
                }
                food(other, "2026-11-18", 1, 1)
                assertEquals(1L, store.highEvidence(other, "nutrition"))
                release.countDown()
                assertEquals("READY", reader.get()["projectionState"])
                update.get()
                deletion.get()
            } finally { release.countDown() }
        }
        assertTrue(store.deleted(user))
        assertEquals(0L, store.highEvidence(user, "nutrition"))
        assertEquals(0L, store.highEvidence(user, "user"))
        assertNull(calendar.active(user))
        assertEquals(403, assertThrows(ProgressFailure::class.java) { reads.today(user) }.status)
    }

    @Test
    fun `only the first goal takes effect immediately and an after midnight correction changes only live facts`() {
        val user = UUID.randomUUID()
        val date = LocalDate.parse("2026-11-18")
        val end = Instant.parse("2026-11-18T21:00:00Z")
        val clock = Clock.fixed(end.plusSeconds(5), java.time.ZoneOffset.UTC)
        val calendar = ProgressCalendar(store, mapper, clock)
        val reads = ProgressReads(store, calendar, clock, mapper)
        userBaseline(user)
        group(user, "user", 1, 1, "2026-11-18T09:00:00Z", "0/A201")
        group(user, "user", 2, 2, "2026-11-18T10:00:00Z", "0/A202")
        val oldGoal = store.latest(user, "user.goal.changed", user.toString())!!.payload.path("nutritionGoalVersion")
        val next = (oldGoal as tools.jackson.databind.node.ObjectNode).deepCopy()
        next.put("id", UUID.randomUUID().toString()).put("revision", 2)
        next.putObject("calories").put("kind", "RANGE").put("low", 1000).put("high", 1500)
        receive(user, "user.goal.changed", "user", wire = 2, revision = 3,
            data = mapOf("sourceSeq" to 3, "nutritionGoalVersion" to next))
        group(user, "user", 3, 3, "2026-11-18T11:00:00Z", "0/A203")
        food(user, date.toString(), 1, 1, calories = "2000", protein = "100")
        group(user, "nutrition", 1, 1, end.minusNanos(1000).toString(), "0/A204")
        calendar.run(user, end.minusNanos(1000))
        assertEquals(2L, calendar.active(user)?.goalSequence)
        cut(user, "user", end, 3, 3, "0/A205")
        calendar.run(user, end)
        assertNull(calendar.confirmed(user, date))
        cut(user, "nutrition", end, 1, 1, "0/A206")
        calendar.run(user, end.plusSeconds(1))
        assertEquals("AWAITING_SOURCE", reads.today(user)["projectionState"])
        repeat(2) { calendar.run(user) }
        assertEquals(3L, calendar.active(user)?.goalSequence)
        food(user, date.toString(), 2, 2, calories = "2400", protein = "100")
        group(user, "nutrition", 2, 2, end.plusNanos(1000).toString(), "0/A207")
        val row = mapper.valueToTree<tools.jackson.databind.JsonNode>(reads.day(user, date))
        assertEquals("2400", row.path("facts").path("caloriesKcal").stringValue())
        assertEquals("2000", row.path("achievement").path("caloriesKcalAtClose").stringValue())
        assertEquals(1L, row.path("achievement").path("goalRevisionAtClose").longValue())
        assertEquals("MACROS_MET", row.path("achievement").path("outcome").stringValue())
    }

    @Test
    fun `pre-upgrade results without a baseline remain hidden until operator reconciliation`() {
        val user = UUID.randomUUID()
        val date = LocalDate.parse("2026-11-18")
        val end = Instant.parse("2026-11-19T00:00:00Z")
        val clock = Clock.fixed(end.plusSeconds(5), java.time.ZoneOffset.UTC)
        val calendar = ProgressCalendar(store, mapper, clock)
        val reads = ProgressReads(store, calendar, clock, mapper)
        receive(user, "user.profile.updated", "user", revision = 5, data = mapOf(
            "sourceSeq" to 1, "timezone" to "UTC", "baseline" to false, "hasAcceptedGoal" to true, "goalRevision" to 1,
        ))
        group(user, "user", 1, 1, "2026-11-18T09:00:00Z", "0/A137")
        store.jdbc.update("""INSERT INTO calendar_days VALUES (?,?,'UTC','CLOSED',?,?,1,NULL)""",
            user, date, end.minusSeconds(3600).sqlTime(), end.sqlTime())
        store.jdbc.update("""INSERT INTO day_results(user_id,local_date,outcome,cheat_day,credit,nutrition_before_seq,user_before_seq,facts)
            VALUES (?,?,'NOT_APPLICABLE',false,0,0,1,'{}')""", user, date)
        store.jdbc.update("UPDATE progress_accounts SET last_confirmed_date=? WHERE user_id=?", date, user)
        val range = mapper.valueToTree<tools.jackson.databind.JsonNode>(reads.range(user, date, date))
        val row = range.path("days").single()
        assertEquals("AWAITING_SOURCE", row.path("calendar").path("state").stringValue())
        assertEquals("AWAITING_SOURCE", row.path("projectionState").stringValue())
        assertTrue(row.path("achievement").isNull)
        assertTrue(row.path("streak").path("lastConfirmed").isNull)
        assertEquals(0, range.path("summary").path("closedDays").intValue())
        assertNotNull(calendar.confirmed(user, date))
    }

    @Test
    fun `a pending group contradicting a cut prevents permanent certification`() {
        val user = UUID.randomUUID()
        val date = LocalDate.parse("2026-11-18")
        val end = Instant.parse("2026-11-18T21:00:00Z")
        val clock = Clock.fixed(end.plusSeconds(5), java.time.ZoneOffset.UTC)
        val calendar = ProgressCalendar(store, mapper, clock)
        userBaseline(user)
        group(user, "user", 1, 2, "2026-11-18T09:00:00Z", "0/A141")
        group(user, "nutrition", 1, 1, end.minusSeconds(1).toString(), "0/A142")
        cut(user, "nutrition", end, 0, 0, "0/A143")
        cut(user, "user", end, 2, 2, "0/A144")
        calendar.run(user)
        assertNull(calendar.confirmed(user, date))
        assertEquals("CLOSING", calendar.active(user)?.state)
    }

    @Test
    fun `weight ranking compares instants before breaking ties by UUID`() {
        val user = UUID.randomUUID()
        val day = LocalDate.parse("2026-11-18")
        val clock = Clock.systemUTC()
        val reads = ProgressReads(store, ProgressCalendar(store, mapper, clock), clock, mapper)
        fun weight(key: Int, at: String, date: LocalDate = day) {
            val id = UUID(1, key.toLong())
            receive(user, "health.weight.changed", "health", wire = 2, revision = 1, data = mapOf(
                "measurementId" to id, "measurementLocalDate" to date.toString(), "measuredAt" to at,
                "valueKg" to 71, "source" to "MANUAL", "deleted" to false,
            ))
        }
        weight(1, "2026-11-18T12:00:00+03:00")
        weight(2, "2026-11-18T10:00:00.000Z")
        weight(3, "2026-11-18T10:00:00Z")
        val earliest = LocalDate.of(1, 1, 1)
        weight(4, "0000-12-31T23:59:59Z", earliest)
        fun checkWinner(key: Int) {
            val id = UUID(1, key.toLong()).toString()
            val weights = mapper.valueToTree<tools.jackson.databind.JsonNode>(reads.weights(user, day, day))
            assertEquals(id, weights.path("latestKnown").path("measurementId").stringValue())
            assertEquals(id, weights.path("points").single().path("measurementId").stringValue())
            val diary = mapper.valueToTree<tools.jackson.databind.JsonNode>(reads.day(user, day))
            assertEquals(id, diary.path("facts").path("weight").path("measurementId").stringValue())
        }
        checkWinner(3)
        weight(5, "2026-11-18T10:00:00.000001Z")
        checkWinner(5)
        val old = mapper.valueToTree<tools.jackson.databind.JsonNode>(reads.weights(user, earliest, earliest))
        assertEquals(UUID(1, 4).toString(), old.path("points").single().path("measurementId").stringValue())
    }

    @Test
    fun `weights outside Health precision cannot break period arithmetic`() {
        val user = UUID.randomUUID()
        for (invalid in listOf("70.123", "1000")) {
            assertThrows(InvalidProgressEvent::class.java) {
                receive(user, "health.weight.changed", "health", wire = 2, revision = 1, data = mapOf(
                    "measurementId" to UUID.randomUUID(), "measurementLocalDate" to "2026-11-18",
                    "measuredAt" to "2026-11-18T12:00:00Z", "valueKg" to invalid.toBigDecimal(),
                    "source" to "MANUAL", "deleted" to false,
                ))
            }
        }
    }

    @Test
    fun `weights persisted with extra precision retain their exact period change`() {
        val user = UUID.randomUUID()
        val day = LocalDate.parse("2026-11-18")
        store.ensureAccount(user)
        listOf("70.123", "70.00").forEachIndexed { index, kg ->
            val id = UUID.randomUUID()
            val localDate = day.plusDays(index.toLong())
            val data = mapper.createObjectNode().put("measurementId", id.toString()).put("deleted", false)
                .put("measurementLocalDate", localDate.toString()).put("measuredAt", "${localDate}T12:00:00Z")
                .put("valueKg", kg.toBigDecimal()).put("source", "MANUAL")
            store.recordFact(user, SourceFact("health", "health.weight.changed", id.toString(), 1, null, data), UUID.randomUUID())
        }
        val clock = Clock.systemUTC()
        val reads = ProgressReads(store, ProgressCalendar(store, mapper, clock), clock, mapper)
        assertEquals("-0.123", reads.weights(user, day, day.plusDays(1))["periodChangeKg"])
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
                "calories" to band(1800, 2200), "proteinG" to band(90, 120), "fatG" to band(8, 15), "carbsG" to band(10, 20)),
        ))
    }

    private fun group(user: UUID, owner: String, first: Long, last: Long, at: String, lsn: String) {
        receive(user, "$owner.progress_commit.recorded", owner,
            data = mapOf("firstSeq" to first, "lastSeq" to last, "committedAt" to at, "endLsn" to lsn))
    }

    private fun cut(user: UUID, owner: String, at: Instant, before: Long, through: Long, lsn: String) {
        receive(user, "$owner.progress_cut.confirmed", owner,
            data = mapOf("boundary" to at.toString(), "beforeSeq" to before, "throughSeq" to through, "endLsn" to lsn))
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
            "user.profile.updated", "user.goal.changed", "user.hydration_goal.changed" -> "user" to user.toString()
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
