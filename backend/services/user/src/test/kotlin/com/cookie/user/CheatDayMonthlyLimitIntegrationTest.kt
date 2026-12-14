package com.cookie.user

import com.cookie.platform.postgres.CommitMarkerReader
import com.cookie.user.application.UserService
import com.cookie.user.domain.OverrideCommand
import com.cookie.user.domain.OverrideType
import com.cookie.user.domain.ProfileChange
import com.cookie.user.domain.UserFailure
import com.cookie.user.persistence.JdbcUserStore
import org.assertj.core.api.Assertions.*
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.*
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Path
import java.time.*
import java.util.UUID
import java.util.concurrent.*
import com.cookie.contracts.calendar.OpenDay
import com.cookie.user.persistence.CheatMonthSlots
import com.cookie.user.persistence.verifiedDay

@Tag("integration")
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CheatDayMonthlyLimitIntegrationTest {
    companion object {
        @Container @JvmStatic val postgres = PostgreSQLContainer("postgres:18.7-alpine")
            .withCommand("postgres", "-c", "wal_level=logical")
    }

    private val clock = Clock.systemUTC()
    private val future = LocalDate.now(clock).plusMonths(1).withDayOfMonth(10)
    private lateinit var capture: TestCommitCapture
    @AfterAll fun stopCapture() { if (::capture.isInitialized) capture.close() }
    private val mapper = JsonMapper.builder().findAndAddModules().build()
    private lateinit var owner: JdbcTemplate
    private lateinit var store: JdbcUserStore
    private lateinit var service: UserService

    @BeforeAll fun setup() {
        val source = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
        owner = JdbcTemplate(source)
        owner.execute("CREATE ROLE user_app LOGIN PASSWORD 'runtime-test'")
        Flyway.configure().dataSource(source).load().migrate()
        val runtime = DriverManagerDataSource(postgres.jdbcUrl, "user_app", "runtime-test")
        store = JdbcUserStore(JdbcTemplate(runtime), TransactionTemplate(DataSourceTransactionManager(runtime)), mapper, clock)
        service = UserService(store)
        capture = TestCommitCapture(postgres, owner)
    }

    private fun activate(): UUID = store.newId().also { service.profile(it) }

    @Test fun `hydration and cheat day writes preserve profile version`() {
        val user=activate(); val profile=service.profile(user)
        val first=service.setHydration(user,UUID.randomUUID(),2000)
        val date=future
        service.setOverride(user,UUID.randomUUID(),date,OverrideCommand(OverrideType.CHEAT_DAY,unlimitedCalories=true))
        service.deleteOverride(user,UUID.randomUUID(),date)
        val second=service.setHydration(user,UUID.randomUUID(),2100)
        val updated=service.update(user,UUID.randomUUID(),ProfileChange(profile.version,locale="en"))
        assertThat(updated.version).isEqualTo(profile.version+1)
        assertThat(listOf(first.revision,second.revision)).containsExactly(1L,2L)
        assertThat(owner.queryForList("SELECT aggregate_version FROM outbox_events WHERE user_id=? AND event_type NOT LIKE 'user.progress_%' ORDER BY aggregate_version",Long::class.java,user))
            .containsExactly(1L,2L,3L,4L,5L,6L)
    }
    @Test fun `one cheat day per calendar month under contention and deletion permits replacement`() {
        val a=activate();val barrier=CyclicBarrier(2);val value=OverrideCommand(OverrideType.CHEAT_DAY,unlimitedCalories=true)
        val results=listOf(future, future.plusDays(1)).map { raw -> CompletableFuture.supplyAsync {
            barrier.await();runCatching { service.setOverride(a,UUID.randomUUID(),raw,value) }
        } }.map { it.join() }
        assertThat(results.count { it.isSuccess }).isEqualTo(1)
        assertThat(results.mapNotNull { it.exceptionOrNull()?.message }).containsExactly("CHEAT_DAY_LIMIT_REACHED")
        val winner=results.single { it.isSuccess }.getOrThrow();val key=UUID.randomUUID()
        service.deleteOverride(a,key,winner.localDate);service.deleteOverride(a,key,winner.localDate)
        assertThat(service.setOverride(a,UUID.randomUUID(),future.plusDays(2),value).value.type).isEqualTo(OverrideType.CHEAT_DAY)
    }
    @Test fun `legacy override command replays cannot restore or delete a replacement`() {
        val account = activate()
        val date = future
        val key = UUID.randomUUID()
        val cheat = OverrideCommand(OverrideType.CHEAT_DAY, unlimitedCalories = true)
        val original = service.setOverride(account, key, date, cheat)
        service.deleteOverride(account, key, date)
        // V003 used these names with exactly the same canonical fingerprints.
        owner.update("UPDATE idempotency_commands SET operation=replace(operation, 'cheat-day:', 'override:') WHERE user_id=?", account)
        val replay = service.setOverride(account, key, date, cheat)
        val count = owner.queryForObject("SELECT count(*) FROM daily_goal_overrides WHERE user_id=?", Int::class.java, account)
        val replacement = service.setOverride(account, UUID.randomUUID(), date, cheat)
        service.deleteOverride(account, key, date)
        assertAll(
            { assertThat(replay).isEqualTo(original) },
            { assertThat(count).isZero() },
            { assertThat(service.override(account, date)).isEqualTo(replacement) },
            { assertThat(owner.queryForObject("SELECT count(*) FROM outbox_events WHERE user_id=? AND event_type NOT LIKE 'user.progress_%'", Int::class.java, account)).isEqualTo(4) },
        )
    }

    @Test fun moveReservesBothMonthsAndChecksRevision() {
        val user = activate()
        val target = future.plusMonths(1)
        val command = OverrideCommand(OverrideType.CHEAT_DAY, unlimitedCalories = true)
        val original = service.setOverride(user, UUID.randomUUID(), future, command)
        service.setOverride(user, UUID.randomUUID(), target.plusDays(1), command)
        assertThatThrownBy { service.moveOverride(user, UUID.randomUUID(), future, target, original.revision) }
            .hasMessage("CHEAT_DAY_LIMIT_REACHED")
        assertThat(service.override(user, future)).isEqualTo(original)
        service.deleteOverride(user, UUID.randomUUID(), target.plusDays(1))
        val key = UUID.randomUUID()
        val moved = service.moveOverride(user, key, future, target, original.revision)
        assertThat(service.moveOverride(user, key, future, target, original.revision)).isEqualTo(moved)
        assertThat(service.override(user, target)).isEqualTo(moved)
        assertThatThrownBy { service.moveOverride(user, UUID.randomUUID(), target, future, original.revision) }
            .hasMessage("VERSION_CONFLICT")
        assertThatThrownBy { service.override(user, future) }.hasMessage("OVERRIDE_NOT_FOUND")
        assertThat(owner.queryForObject("""SELECT count(*) FROM progress_source_commits
            WHERE user_id=? AND last_seq=first_seq+1""", Int::class.java, user)).isOne()
        service.setOverride(user, UUID.randomUUID(), future, command)
    }

    @Test fun cancellationBeforeCloseAllowsOneReplacement() {
        val user = activate()
        val day = future
        val command = OverrideCommand(OverrideType.CHEAT_DAY, unlimitedCalories = true)
        service.setOverride(user, UUID.randomUUID(), day, command)
        val key = UUID.randomUUID()
        service.deleteOverride(user, key, day)
        service.deleteOverride(user, key, day)
        service.setOverride(user, UUID.randomUUID(), day.plusDays(2), command)
        assertThatThrownBy { service.setOverride(user, UUID.randomUUID(), day.plusDays(3), command) }
            .isInstanceOf(UserFailure::class.java).hasMessage("CHEAT_DAY_LIMIT_REACHED")
        service.setOverride(user, UUID.randomUUID(), day.plusMonths(1), command)
    }

    @Test fun closedCheatDayCannotReleaseThisMonth() {
        val account = activate()
        val day = future
        val command = OverrideCommand(OverrideType.CHEAT_DAY, unlimitedCalories = true)
        service.update(account, UUID.randomUUID(), ProfileChange(1, timezone = "Europe/Moscow"))
        service.setOverride(account, UUID.randomUUID(), day, command)

        val tomorrow = Clock.fixed(day.plusDays(1).atStartOfDay(ZoneId.of("Europe/Moscow")).toInstant(), ZoneOffset.UTC)
        val next = UserService(JdbcUserStore(store.jdbc, store.transactions, mapper, tomorrow, tomorrow::instant))
        val cancellation = runCatching { next.deleteOverride(account, UUID.randomUUID(), day) }
        val replacement = runCatching { next.setOverride(account, UUID.randomUUID(), day.plusDays(2), command) }
        org.junit.jupiter.api.assertAll(
            { assertThat((cancellation.exceptionOrNull() as? UserFailure)?.status).describedAs("DELETE on a closed day").isEqualTo(409) },
            { assertThat(replacement.exceptionOrNull()).hasMessage("CHEAT_DAY_LIMIT_REACHED") },
            { assertThat(next.override(account, day).value.type).isEqualTo(OverrideType.CHEAT_DAY) },
        )
    }

    @Test fun runtimeCannotRewriteSpentSlotOrForgeCommit() {
        val user = activate()
        service.setOverride(user, UUID.randomUUID(), future, OverrideCommand(OverrideType.CHEAT_DAY, unlimitedCalories = true))
        val next = UserService(JdbcUserStore(store.jdbc, store.transactions, mapper, clock) {
            future.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()
        })
        assertThatThrownBy { next.deleteOverride(user, UUID.randomUUID(), future) }.hasMessage("DAY_CLOSED")
        assertThat(store.jdbc.queryForObject("SELECT state FROM cheat_month_slots WHERE user_id=?", String::class.java, user)).isEqualTo("SPENT")
        assertThat(store.jdbc.update("UPDATE cheat_month_slots SET state='RESERVED',consumed_at=NULL WHERE user_id=?", user)).isZero()
        assertThatThrownBy { store.jdbc.update("DELETE FROM daily_goal_overrides WHERE user_id=?", user) }
            .isInstanceOf(org.springframework.dao.DataAccessException::class.java)
        assertThatThrownBy { store.jdbc.update("UPDATE override_changes SET decision='APPLIED' WHERE user_id=?", user) }
            .isInstanceOf(org.springframework.dao.DataAccessException::class.java)
    }

    @Test fun lateMoveKeepsOriginalAndReleasesOnlyTheTargetMonth() {
        val user = activate()
        val target = future.plusMonths(1)
        val command = OverrideCommand(OverrideType.CHEAT_DAY, unlimitedCalories = true)
        val original = service.setOverride(user, UUID.randomUUID(), future, command)
        val key = UUID.randomUUID()
        store.transactions.executeWithoutResult {
            store.lock(user)
            val boundary = store.calendarNow().plusMillis(500).truncatedTo(java.time.temporal.ChronoUnit.MICROS)
            val shortenedDay = OpenDay(future, ZoneOffset.UTC, boundary)
            CheatMonthSlots(store) { shortenedDay }.reserve(user, key, "move", future, target, original.revision)
            store.jdbc.query("SELECT pg_sleep_until(?::timestamptz)", { _, _ -> Unit }, boundary.atOffset(ZoneOffset.UTC))
        }
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).until {
            owner.queryForObject("""SELECT decision='REJECTED' AND last_seq=first_seq+1 FROM override_changes
                WHERE user_id=? AND command_key=?""", Boolean::class.java, user, key) == true
        }
        assertThat(service.override(user, future)).isEqualTo(original)
        assertThatThrownBy { service.override(user, target) }.hasMessage("OVERRIDE_NOT_FOUND")
        service.setOverride(user, UUID.randomUUID(), target, command)
        assertThatThrownBy { service.setOverride(user, UUID.randomUUID(), future.plusDays(1), command) }
            .hasMessage("CHEAT_DAY_LIMIT_REACHED")
    }

    @Test fun delayedCancellationCannotReleaseMonthAfterCertifiedCut() {
        val user = activate()
        val date = future
        val value = OverrideCommand(OverrideType.CHEAT_DAY, unlimitedCalories = true)
        service.setOverride(user, UUID.randomUUID(), date, value)
        // Simulate the fixed boundary in the WAL time domain. No server clock changes.
        val boundary = requireNotNull(store.transactions.execute {
            val cut = store.jdbc.queryForObject(
                "SELECT date_trunc('second',clock_timestamp()) + interval '2 seconds'", OffsetDateTime::class.java,
            )!!
            store.lock(user)
            val shortenedDay = OpenDay(date, ZoneOffset.UTC, cut.toInstant())
            CheatMonthSlots(store) { shortenedDay }.reserve(user, UUID.randomUUID(), "delete-cheat-day:$date", date, null)
            assertThat(store.jdbc.queryForObject("SELECT clock_timestamp() < ?", Boolean::class.java, cut)).isTrue()
            store.jdbc.query("SELECT pg_sleep_until(?::timestamptz + interval '20 milliseconds')", { _, _ -> Unit }, cut)
            cut
        })
        store.transactions.executeWithoutResult {
            store.lock(user)
            store.progress.requestCut(user, boundary.toInstant())
        }
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).until {
            owner.queryForObject("SELECT count(*) FROM progress_source_cuts WHERE user_id=?", Int::class.java, user) == 1
        }
        val cut = owner.queryForObject("SELECT before_seq FROM progress_source_cuts WHERE user_id=?", Long::class.java, user)
        assertThat(cut).isEqualTo(2L)
        val cancelledAt = owner.queryForObject(
            "SELECT committed_at FROM progress_source_commits WHERE user_id=? AND first_seq=3",
            OffsetDateTime::class.java, user)!!
        assertThat(cancelledAt).isAfter(boundary)
        assertThat(owner.queryForObject(
            "SELECT envelope->'payload'->>'override' FROM progress_source_facts WHERE user_id=? AND source_seq=?",
            String::class.java, user, cut)).isEqualTo("CHEAT_DAY")
        println("Certified before_seq=$cut boundary=$boundary DELETE committed_at=$cancelledAt")
        val tomorrow = Clock.fixed(date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)
        val next = UserService(JdbcUserStore(store.jdbc, store.transactions, mapper, tomorrow, tomorrow::instant))
        assertThatThrownBy { next.setOverride(user, UUID.randomUUID(), date.plusDays(2), value) }
            .isInstanceOf(UserFailure::class.java).hasMessage("CHEAT_DAY_LIMIT_REACHED")
    }
}

internal class TestCommitCapture(postgres: PostgreSQLContainer, owner: JdbcTemplate) : AutoCloseable {
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var running = true
    private val run: Future<*>

    init {
        owner.execute("CREATE ROLE user_progress_capture LOGIN PASSWORD 'capture-test'")
        owner.execute("CREATE ROLE user_progress_replication LOGIN REPLICATION PASSWORD 'replication-test'")
        owner.execute(Path.of("ops/progress-capture.sql").toFile().readLines()
            .filterNot { it.startsWith("\\") }.joinToString("\n"))
        val source = DriverManagerDataSource(postgres.jdbcUrl, "user_progress_capture", "capture-test")
        val journal = JdbcUserStore(JdbcTemplate(source), TransactionTemplate(DataSourceTransactionManager(source)),
            JsonMapper.builder().findAndAddModules().build(), Clock.systemUTC()).progress
        run = executor.submit {
            CommitMarkerReader(postgres.jdbcUrl, "user_progress_replication", "replication-test",
                "user_progress", "progress_commit_markers").use { reader ->
                while (running) {
                    reader.poll(journal::record)
                    Thread.sleep(10)
                }
            }
        }
    }

    override fun close() {
        running = false
        executor.shutdown()
        run.get(10, TimeUnit.SECONDS)
    }
}
