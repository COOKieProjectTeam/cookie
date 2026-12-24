package com.cookie.user

import com.cookie.platform.postgres.CommitMarkerReader
import com.cookie.user.application.UserService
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
        // A separate, empty test database exercises a three-date policy. Production has one.
        owner.execute("CREATE OR REPLACE FUNCTION user_cheat_day_limit() RETURNS integer LANGUAGE sql IMMUTABLE AS 'SELECT 3'")
        val runtime = DriverManagerDataSource(postgres.jdbcUrl, "user_app", "runtime-test")
        store = JdbcUserStore(JdbcTemplate(runtime), TransactionTemplate(DataSourceTransactionManager(runtime)), mapper, clock)
        service = UserService(store)
        capture = TestCommitCapture(postgres, owner)
    }

    private fun activate(): UUID = store.newId().also { service.profile(it) }

    private fun create(user: UUID, date: LocalDate = future, key: UUID = UUID.randomUUID()) =
        service.createCheatDay(user, key, date, Instant.MAX)

    private fun days(user: UUID, date: LocalDate = future) = service.cheatDays(user, YearMonth.from(date), Instant.MAX).days

    @Test fun `hydration and cheat day writes preserve profile version`() {
        val user=activate(); val profile=service.profile(user)
        val first=service.setHydration(user,UUID.randomUUID(),2000)
        val original = create(user)
        service.deleteCheatDay(user, UUID.randomUUID(), original.id, original.revision, Instant.MAX)
        val second=service.setHydration(user,UUID.randomUUID(),2100)
        val updated=service.update(user,UUID.randomUUID(),ProfileChange(profile.version,locale="en"))
        assertThat(updated.version).isEqualTo(profile.version+1)
        assertThat(listOf(first.revision,second.revision)).containsExactly(1L,2L)
        assertThat(owner.queryForList("SELECT aggregate_version FROM outbox_events WHERE user_id=? AND event_type NOT LIKE 'user.progress_%' ORDER BY aggregate_version",Long::class.java,user))
            .containsExactly(1L,2L,3L,4L,5L,6L)
    }
    @Test fun onlyOneConcurrentCreateCanClaimTheThirdSlotAndDeletionAllowsOneReplacement() {
        val user = activate()
        val first = create(user)
        val second = create(user, future.plusDays(1))
        val barrier = CyclicBarrier(2)
        val results = Executors.newFixedThreadPool(2).use { pool ->
            listOf(future.plusDays(2), future.plusDays(3)).map { date ->
                CompletableFuture.supplyAsync({
                    barrier.await(5, TimeUnit.SECONDS)
                    runCatching { create(user, date) }
                }, pool)
            }.map { it.get(10, TimeUnit.SECONDS) }
        }
        assertThat(results.mapNotNull { it.exceptionOrNull()?.message }).containsExactly("CHEAT_DAY_LIMIT_REACHED")
        val winner = results.single { it.isSuccess }.getOrThrow()
        val full = service.cheatDays(user, YearMonth.from(future), Instant.MAX)
        assertThat(full.limit).isEqualTo(3)
        assertThat(full.remaining).isZero()
        assertThat(full.days).containsExactly(first, second, winner)
        assertThatThrownBy { create(user, future.plusDays(4)) }.hasMessage("CHEAT_DAY_LIMIT_REACHED")
        val key = UUID.randomUUID()
        service.deleteCheatDay(user, key, winner.id, winner.revision, Instant.MAX)
        service.deleteCheatDay(user, key, winner.id, winner.revision, Instant.MAX)
        val replacement = create(user, future.plusDays(5))
        assertThat(days(user)).containsExactly(first, second, replacement)
        assertThat(days(activate())).isEmpty()
    }

    @Test fun replayAfterDeleteCannotRestoreOrCancelAReplacement() {
        val account = activate()
        val key = UUID.randomUUID()
        val original = create(account, key = key)
        service.deleteCheatDay(account, key, original.id, original.revision, Instant.MAX)
        assertThat(create(account, key = key)).isEqualTo(original)
        assertThat(days(account)).isEmpty()
        val replacement = create(account)
        service.deleteCheatDay(account, key, original.id, original.revision, Instant.MAX)
        assertThat(days(account)).containsExactly(replacement)
        assertThat(owner.queryForObject("""SELECT count(*) FROM outbox_events WHERE user_id=?
            AND event_type NOT LIKE 'user.progress_%'""", Int::class.java, account)).isEqualTo(4)
    }

    @Test fun sameMonthMoveReusesSlotAndRejectsDuplicateDates() {
        val user = activate()
        val first = create(user)
        val second = create(user, future.plusDays(1))
        val third = create(user, future.plusDays(2))
        assertThatThrownBy { create(user) }.hasMessage("CHEAT_DAY_ALREADY_EXISTS")
        assertThatThrownBy {
            service.moveCheatDay(user, UUID.randomUUID(), second.id, first.localDate, second.revision, Instant.MAX)
        }.hasMessage("CHEAT_DAY_ALREADY_EXISTS")
        val moved = service.moveCheatDay(user, UUID.randomUUID(), second.id, future.plusDays(3), second.revision, Instant.MAX)
        assertThat(moved.id).isEqualTo(second.id)
        assertThat(moved.revision).isGreaterThan(second.revision)
        assertThat(days(user)).containsExactly(first, third, moved)
        assertThatThrownBy { create(user, second.localDate) }.hasMessage("CHEAT_DAY_LIMIT_REACHED")
        assertThatThrownBy { service.deleteCheatDay(user, UUID.randomUUID(), moved.id, second.revision, Instant.MAX) }
            .hasMessage("VERSION_CONFLICT")
    }

    @Test fun moveReservesBothMonthsAndChecksRevision() {
        val user = activate()
        val target = future.plusMonths(1)
        val original = create(user)
        val others = (1L..3L).map { create(user, target.plusDays(it)) }
        assertThatThrownBy { service.moveCheatDay(user, UUID.randomUUID(), original.id, target, original.revision, Instant.MAX) }
            .hasMessage("CHEAT_DAY_LIMIT_REACHED")
        assertThat(days(user)).containsExactly(original)
        assertThat(days(user, target)).isEqualTo(others)
        service.deleteCheatDay(user, UUID.randomUUID(), others[1].id, others[1].revision, Instant.MAX)
        val key = UUID.randomUUID()
        val moved = service.moveCheatDay(user, key, original.id, target, original.revision, Instant.MAX)
        assertThat(service.moveCheatDay(user, key, original.id, target, original.revision, Instant.MAX)).isEqualTo(moved)
        assertThat(days(user, target)).containsExactly(moved, others[0], others[2])
        assertThatThrownBy { service.moveCheatDay(user, UUID.randomUUID(), original.id, future, original.revision, Instant.MAX) }
            .hasMessage("VERSION_CONFLICT")
        assertThat(days(user)).isEmpty()
        assertThat(owner.queryForObject("""SELECT count(*) FROM progress_source_commits
            WHERE user_id=? AND last_seq=first_seq+1""", Int::class.java, user)).isOne()
        create(user)
    }

    @Test fun closedCheatDayCannotReleaseThisMonth() {
        val account = activate()
        val day = future
        service.update(account, UUID.randomUUID(), ProfileChange(1, timezone = "Europe/Moscow"))
        val original = create(account)
        create(account, day.plusDays(3))
        create(account, day.plusDays(4))

        val tomorrow = Clock.fixed(day.plusDays(1).atStartOfDay(ZoneId.of("Europe/Moscow")).toInstant(), ZoneOffset.UTC)
        val next = UserService(JdbcUserStore(store.jdbc, store.transactions, mapper, tomorrow, tomorrow::instant))
        assertThatThrownBy { next.deleteCheatDay(account, UUID.randomUUID(), original.id, original.revision, Instant.MAX) }
            .hasMessage("DAY_CLOSED")
        assertThatThrownBy { next.moveCheatDay(account, UUID.randomUUID(), original.id, day.plusMonths(1), original.revision, Instant.MAX) }
            .hasMessage("DAY_CLOSED")
        assertThatThrownBy { next.createCheatDay(account, UUID.randomUUID(), day.plusDays(2), Instant.MAX) }
            .hasMessage("CHEAT_DAY_LIMIT_REACHED")
        assertThat(days(account)).hasSize(3).contains(original)
    }

    @Test fun runtimeCannotRewriteSpentSlotOrForgeCommit() {
        val user = activate()
        val original = create(user)
        val next = UserService(JdbcUserStore(store.jdbc, store.transactions, mapper, clock) {
            future.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()
        })
        assertThatThrownBy { next.deleteCheatDay(user, UUID.randomUUID(), original.id, original.revision, Instant.MAX) }.hasMessage("DAY_CLOSED")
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
        val original = create(user)
        val sibling = create(user, future.plusDays(1))
        val otherMonth = create(user, target.plusDays(1))
        val key = UUID.randomUUID()
        store.transactions.executeWithoutResult {
            store.lock(user)
            val boundary = store.calendarNow().plusMillis(500).truncatedTo(java.time.temporal.ChronoUnit.MICROS)
            val shortenedDay = OpenDay(future, ZoneOffset.UTC, boundary)
            CheatMonthSlots(store) { shortenedDay }.reserve(user, key, "move", original.id, target, original.revision)
            store.jdbc.query("SELECT pg_sleep_until(?::timestamptz)", { _, _ -> Unit }, boundary.atOffset(ZoneOffset.UTC))
        }
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).until {
            owner.queryForObject("""SELECT decision='REJECTED' AND last_seq=first_seq+1 FROM override_changes
                WHERE user_id=? AND command_key=?""", Boolean::class.java, user, key) == true
        }
        assertThat(days(user)).containsExactly(original, sibling)
        assertThat(days(user, target)).containsExactly(otherMonth)
        create(user, target)
        create(user, target.plusDays(2))
        create(user, future.plusDays(2))
        assertThatThrownBy { create(user, future.plusDays(3)) }.hasMessage("CHEAT_DAY_LIMIT_REACHED")
    }

    @Test fun delayedCancellationCannotReleaseMonthAfterCertifiedCut() {
        val user = activate()
        val date = future
        val original = create(user)
        // Simulate the fixed boundary in the WAL time domain. No server clock changes.
        val boundary = requireNotNull(store.transactions.execute {
            val cut = store.jdbc.queryForObject(
                "SELECT date_trunc('second',clock_timestamp()) + interval '2 seconds'", OffsetDateTime::class.java,
            )!!
            store.lock(user)
            val shortenedDay = OpenDay(date, ZoneOffset.UTC, cut.toInstant())
            CheatMonthSlots(store) { shortenedDay }.reserve(user, UUID.randomUUID(), "delete-cheat-day", original.id, null, original.revision)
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
        next.createCheatDay(user, UUID.randomUUID(), date.plusDays(3), Instant.MAX)
        next.createCheatDay(user, UUID.randomUUID(), date.plusDays(4), Instant.MAX)
        assertThatThrownBy { next.createCheatDay(user, UUID.randomUUID(), date.plusDays(2), Instant.MAX) }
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
