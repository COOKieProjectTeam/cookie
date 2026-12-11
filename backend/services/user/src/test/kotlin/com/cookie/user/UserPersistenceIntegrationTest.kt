package com.cookie.user

import com.cookie.platform.postgres.CommitMarkerReader
import com.cookie.user.application.UserService
import com.cookie.user.domain.*
import com.cookie.user.persistence.*
import org.assertj.core.api.Assertions.*
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.*
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Path
import java.time.*
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

@Tag("integration")
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class UserPersistenceIntegrationTest {
    private lateinit var owner:JdbcTemplate
    private lateinit var store:JdbcUserStore
    private lateinit var events:LifecycleEvents
    private lateinit var service:UserService
    private val mapper=JsonMapper.builder().findAndAddModules().build()
    private val clock=Clock.fixed(Instant.parse("2026-10-23T00:30:00Z"),ZoneOffset.UTC)
    @BeforeAll fun setup() {
        val source=DriverManagerDataSource(postgres.jdbcUrl,postgres.username,postgres.password)
        owner=JdbcTemplate(source)
        owner.execute("CREATE ROLE user_app LOGIN PASSWORD 'test-only-runtime'")
        Flyway.configure().dataSource(source).load().migrate()
        val runtime=DriverManagerDataSource(postgres.jdbcUrl,"user_app","test-only-runtime")
        store=JdbcUserStore(JdbcTemplate(runtime),TransactionTemplate(DataSourceTransactionManager(runtime)),mapper,clock)
        events=LifecycleEvents(store);service=UserService(store)
    }
    @BeforeEach fun clean() {
        owner.execute("TRUNCATE profiles,account_tombstones,inbox_events,outbox_events,message_quarantine,progress_source_accounts CASCADE")
    }
    private fun id()=store.newId()
    private fun activate(user:UUID=id()):UUID { events.handle("cookie.events.account.activated.v1",event(user));return user }
    private fun event(user:UUID,type:String="account.activated",id:UUID=id(),version:Long=1)=mapper.writeValueAsBytes(mapOf(
        "event_id" to id,"event_type" to type,"event_version" to version,"producer" to "identity","aggregate_type" to "account",
        "aggregate_id" to user,"occurred_at" to clock.instant(),"payload" to if(type=="account.activated") mapOf("userId" to user,"accountMetadata" to mapOf("registeredWith" to "email"))
        else mapOf("accountId" to user,"deletionRequestId" to id(),"requestedAt" to clock.instant())))
    @Test fun `activation retry and concurrent duplicate create one profile and event`() {
        val user=id();val bytes=event(user)
        val calls=(1..8).map { CompletableFuture.runAsync { events.handle("cookie.events.account.activated.v1",bytes) } }
        calls.forEach { it.join() }
        assertThat(service.profile(user).version).isEqualTo(1)
        assertThat(owner.queryForObject("SELECT count(*) FROM inbox_events",Int::class.java)).isEqualTo(1)
        assertThat(owner.queryForObject("SELECT count(*) FROM outbox_events",Int::class.java)).isEqualTo(1)
    }
    @Test fun `profile conflict rolls back and a retry returns original response`() {
        val user=activate();val key=UUID.randomUUID();val patch=ProfileChange(1,timezone="Europe/Moscow")
        val changed=service.update(user,key,patch)
        assertThat(service.update(user,key,patch)).isEqualTo(changed)
        assertThatThrownBy { service.update(user,key,patch.copy(locale="en")) }.isInstanceOf(UserFailure::class.java).hasMessage("IDEMPOTENCY_CONFLICT")
        assertThatThrownBy { service.update(user,UUID.randomUUID(),ProfileChange(1,locale="en")) }.hasMessage("VERSION_CONFLICT")
        assertThat(service.profile(user).locale).isEqualTo("ru")
        assertThat(owner.queryForObject("SELECT count(*) FROM outbox_events",Int::class.java)).isEqualTo(2)
    }
    @Test fun `concurrent profile updates have one winner`() {
        val user=activate();val barrier=CyclicBarrier(2)
        val calls=listOf("en","ru").map { locale -> CompletableFuture.supplyAsync {
            barrier.await();runCatching { service.update(user,UUID.randomUUID(),ProfileChange(1,locale=locale)) }
        } }
        assertThat(calls.count { it.join().isSuccess }).isEqualTo(1)
        assertThat(calls.mapNotNull { it.join().exceptionOrNull()?.message }).containsExactly("VERSION_CONFLICT")
    }
    @Test fun `hydration and cheat day writes preserve profile version`() {
        val user=activate(); val profile=service.profile(user)
        val first=service.setHydration(user,UUID.randomUUID(),2000)
        val date=LocalDate.parse("2026-10-23")
        service.setOverride(user,UUID.randomUUID(),date,OverrideCommand(OverrideType.CHEAT_DAY,unlimitedCalories=true))
        service.deleteOverride(user,UUID.randomUUID(),date)
        val second=service.setHydration(user,UUID.randomUUID(),2100)
        val updated=service.update(user,UUID.randomUUID(),ProfileChange(profile.version,locale="en"))
        assertThat(updated.version).isEqualTo(profile.version+1)
        assertThat(listOf(first.revision,second.revision)).containsExactly(1L,2L)
        assertThat(owner.queryForList("SELECT aggregate_version FROM outbox_events WHERE user_id=? ORDER BY aggregate_version",Long::class.java,user))
            .containsExactly(1L,2L,3L,4L,5L,6L)
    }
    @Test fun `water goal follows the effective date before and after New York midnight`() {
        fun serviceAt(instant: String): UserService {
            val fixed = Clock.fixed(Instant.parse(instant), ZoneOffset.UTC)
            return UserService(JdbcUserStore(store.jdbc, store.transactions, mapper, fixed))
        }
        val user = activate()
        val before = serviceAt("2026-12-07T01:00:00Z")
        val first = before.setHydration(user, UUID.randomUUID(), 2000)
        val sameDate = before.setHydration(user, UUID.randomUUID(), 2100)
        before.update(user, UUID.randomUUID(), ProfileChange(before.profile(user).version, timezone = "America/New_York"))
        val previousDate = before.setHydration(user, UUID.randomUUID(), 2200)

        assertThat(first.effectiveFrom).isEqualTo(LocalDate.parse("2026-12-07"))
        assertThat(sameDate.effectiveFrom).isEqualTo(first.effectiveFrom)
        assertThat(previousDate.effectiveFrom).isEqualTo(LocalDate.parse("2026-12-06"))
        assertThat(serviceAt("2026-12-07T04:59:59Z").hydration(user)).isEqualTo(previousDate)
        assertThat(serviceAt("2026-12-07T05:00:00Z").hydration(user)).isEqualTo(sameDate)
    }

    @Test fun `User confirms profile hydration and override in source commit groups`() {
        owner.execute("CREATE ROLE user_progress_capture LOGIN PASSWORD 'capture-test'")
        owner.execute("CREATE ROLE user_progress_replication LOGIN REPLICATION PASSWORD 'replication-test'")
        owner.execute(Path.of("ops/progress-capture.sql").toFile().readLines().filterNot { it.startsWith("\\") }.joinToString("\n"))
        val captureSource = DriverManagerDataSource(postgres.jdbcUrl, "user_progress_capture", "capture-test")
        val capture = JdbcUserStore(JdbcTemplate(captureSource), TransactionTemplate(DataSourceTransactionManager(captureSource)), mapper, clock)
        val user = activate()
        val hydration = requireNotNull(store.transactions.execute {
            val target = service.setHydration(user, UUID.randomUUID(), 1800)
            service.setOverride(user, UUID.randomUUID(), LocalDate.parse("2026-10-23"), OverrideCommand(OverrideType.CHEAT_DAY, unlimitedCalories = true))
            target
        })
        val initialFacts = owner.query(
            "SELECT envelope::text FROM progress_source_facts WHERE user_id=? ORDER BY source_seq",
            { row, _ -> mapper.readTree(row.getString(1)).path("payload") }, user,
        )
        assertThat(initialFacts.map { it.path("sourceSeq").longValue() }).containsExactly(1L, 2L, 3L)
        assertThat(initialFacts.first().path("baseline").booleanValue()).isTrue()
        assertThat(initialFacts.first().path("hasAcceptedGoal").booleanValue()).isFalse()
        assertThat(initialFacts[1].path("id").stringValue()).isEqualTo(hydration.id.toString())
        val boundary = owner.queryForObject(
            "SELECT date_trunc('second',clock_timestamp()) + interval '1 second'", OffsetDateTime::class.java,
        )!!
        owner.query("SELECT pg_sleep_until(?::timestamptz + interval '20 milliseconds')", { _, _ -> Unit }, boundary)
        service.deleteOverride(user, UUID.randomUUID(), LocalDate.parse("2026-10-23"))
        val request = mapper.writeValueAsBytes(mapOf(
            "event_id" to UUID.randomUUID(), "event_type" to "progress.user_cut.requested", "event_version" to 1,
            "occurred_at" to Instant.now().toString(), "producer" to "progress", "aggregate_type" to "progress_source",
            "aggregate_id" to user, "payload" to mapOf("userId" to user, "boundary" to boundary.toInstant().toString()),
        ))
        UserProgressEvents(store).handle("cookie.events.progress.user_cut.requested.v1", request)
        CommitMarkerReader(postgres.jdbcUrl, "user_progress_replication", "replication-test", "user_progress", "progress_commit_markers").use { reader ->
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (System.nanoTime() < deadline && owner.queryForObject("SELECT count(*) FROM progress_source_cuts", Int::class.java) == 0) {
                reader.poll(capture.progress::record)
                Thread.sleep(30)
            }
        }
        assertThat(owner.queryForList("SELECT last_seq FROM progress_source_commits ORDER BY first_seq", Long::class.java))
            .containsExactly(1L, 3L, 4L)
        assertThat(owner.queryForObject("SELECT before_seq FROM progress_source_cuts", Long::class.java)).isEqualTo(3)
        assertThat(store.jdbc.update("DELETE FROM progress_source_accounts WHERE user_id=?", user)).isZero()
        events.handle("cookie.events.account.deletion.requested.v1", event(user, "account.deletion.requested"))
        UserProgressEvents(store).handle("cookie.events.progress.user_cut.requested.v1", request)
        assertThat(owner.queryForObject("SELECT count(*) FROM progress_source_facts", Int::class.java)).isZero()
    }
    @Test fun `existing account reads share locks while deletion waits for readers`() {
        val user=activate()
        val source=DriverManagerDataSource(postgres.jdbcUrl,postgres.username,postgres.password)
        source.connection.use { blocker ->
            blocker.autoCommit=false
            blocker.prepareStatement("SELECT pg_advisory_xact_lock_shared(?)").use {
                it.setLong(1,user.mostSignificantBits xor user.leastSignificantBits);it.execute()
            }
            val read=CompletableFuture.supplyAsync { service.profile(user) }
            try {
                assertThat(read.get(2,TimeUnit.SECONDS).userId).isEqualTo(user)
                val deletion=CompletableFuture.runAsync {
                    events.handle("cookie.events.account.deletion.requested.v1",event(user,"account.deletion.requested"))
                }
                try {
                    assertThatThrownBy { deletion.get(200,TimeUnit.MILLISECONDS) }.isInstanceOf(TimeoutException::class.java)
                } finally { blocker.commit() }
                deletion.get(5,TimeUnit.SECONDS)
                assertThatThrownBy { service.profile(user) }.hasMessage("ACCOUNT_DELETED")
            } finally { blocker.rollback();read.get(5,TimeUnit.SECONDS) }
        }
    }
    @Test fun `parallel first reads bootstrap one profile without lock upgrade deadlock`() {
        val user=id()
        val reads=(1..8).map { CompletableFuture.supplyAsync { service.profile(user) } }
        assertThat(reads.map { it.get(10,TimeUnit.SECONDS).version }).containsOnly(1L)
        assertThat(owner.queryForObject("SELECT count(*) FROM outbox_events WHERE user_id=?",Int::class.java,user)).isEqualTo(1)
    }
    @Test fun `goal and hydration reads need timezone but not diet or allergies`() {
        val user=activate();service.setHydration(user,UUID.randomUUID(),2000)
        owner.execute("REVOKE SELECT ON diet_preferences,allergies FROM user_app")
        try {
            assertThat(AcceptedGoalHistory(store).current(user).path("outcome").asString()).isEqualTo("NO_CALORIE_GOAL")
            assertThat(service.hydration(user).targetMl).isEqualTo(2000)
        } finally { owner.execute("SELECT user_apply_runtime_grants()") }
    }
    @Test fun `legacy history is readable but never an active calorie target`() {
        val a=activate();val b=activate()
        val day=LocalDate.parse("2026-10-22")
        owner.update("""INSERT INTO nutrition_goal_versions(id,user_id,revision,effective_from,calorie_target,protein_g,fat_g,carbs_g,fiber_g,source)
            VALUES (?,?,1,?,2000,100,70,230,25,'MANUAL'),(?,?,2,?,2200,100,70,230,25,'MANUAL')""",
            id(),a,day,id(),a,day)
        val history=AcceptedGoalHistory(store)
        assertThat(history.current(a).path("reason").asString()).isEqualTo("LEGACY_REQUIRES_ASSESSMENT")
        assertThat(history.page(a,null,1).path("items")[0].path("revision").asLong()).isEqualTo(2)
        assertThat(history.page(a,"2",1).path("items")[0].path("revision").asLong()).isEqualTo(1)
        assertThat(history.page(b,null,100).path("items").size()).isZero()
    }
    @Test fun `competing same-key commands converge without duplicate events`() {
        val a=activate();val key=UUID.randomUUID()
        val results=(1..8).map { CompletableFuture.supplyAsync { service.setHydration(a,key,2000) } }.map { it.join() }
        assertThat(results.distinct()).hasSize(1)
        assertThat(service.hydration(a).revision).isEqualTo(1)
        assertThat(owner.queryForObject("SELECT count(*) FROM outbox_events WHERE event_type='user.hydration_goal.changed'",Int::class.java)).isEqualTo(1)
    }
    @Test fun `one cheat day per calendar month under contention and deletion permits replacement`() {
        val a=activate();val barrier=CyclicBarrier(2);val value=OverrideCommand(OverrideType.CHEAT_DAY,unlimitedCalories=true)
        val results=listOf("2026-10-10","2026-10-11").map { raw -> CompletableFuture.supplyAsync {
            barrier.await();runCatching { service.setOverride(a,UUID.randomUUID(),LocalDate.parse(raw),value) }
        } }.map { it.join() }
        assertThat(results.count { it.isSuccess }).isEqualTo(1)
        assertThat(results.mapNotNull { it.exceptionOrNull()?.message }).containsExactly("CHEAT_DAY_LIMIT_REACHED")
        val winner=results.single { it.isSuccess }.getOrThrow();val key=UUID.randomUUID()
        service.deleteOverride(a,key,winner.localDate);service.deleteOverride(a,key,winner.localDate)
        assertThat(service.setOverride(a,UUID.randomUUID(),LocalDate.parse("2026-10-12"),value).value.type).isEqualTo(OverrideType.CHEAT_DAY)
    }
    @Test fun `deletion erases owned data and late activation cannot resurrect`() {
        val a=activate();service.setHydration(a,UUID.randomUUID(),2000)
        events.handle("cookie.events.account.deletion.requested.v1",event(a,"account.deletion.requested"))
        events.handle("cookie.events.account.activated.v1",event(a))
        assertThatThrownBy { service.profile(a) }.hasMessage("ACCOUNT_DELETED")
        listOf("profiles","nutrition_goal_versions","hydration_goal_versions","outbox_events","idempotency_commands").forEach {
            assertThat(owner.queryForObject("SELECT count(*) FROM $it",Int::class.java)).describedAs(it).isZero()
        }
        assertThat(owner.queryForObject("SELECT count(*) FROM account_tombstones",Int::class.java)).isEqualTo(1)
    }
    @Test fun `deletion arriving before activation and concurrent writes dominates`() {
        val a=id();events.handle("cookie.events.account.deletion.requested.v1",event(a,"account.deletion.requested"));activate(a)
        assertThatThrownBy { service.profile(a) }.hasMessage("ACCOUNT_DELETED")
        val b=activate();val barrier=CyclicBarrier(2)
        val deletion=CompletableFuture.runAsync { barrier.await();events.handle("cookie.events.account.deletion.requested.v1",event(b,"account.deletion.requested")) }
        val update=CompletableFuture.runAsync { barrier.await();runCatching { service.setHydration(b,UUID.randomUUID(),2000) } }
        deletion.join();update.join()
        assertThatThrownBy { service.hydration(b) }.hasMessage("ACCOUNT_DELETED")
        assertThat(owner.queryForObject("SELECT count(*) FROM nutrition_goal_versions",Int::class.java)).isZero()
    }
    @Test fun `rollback before inbox commit leaves event replayable`() {
        val a=id();val payload=event(a)
        assertThatThrownBy { store.transactions.executeWithoutResult {
            events.handle("cookie.events.account.activated.v1",payload)
            error("crash before commit")
        } }.hasMessage("crash before commit")
        assertThat(owner.queryForObject("SELECT count(*) FROM inbox_events",Int::class.java)).isZero()
        assertThat(owner.queryForObject("SELECT count(*) FROM profiles",Int::class.java)).isZero()
        events.handle("cookie.events.account.activated.v1",payload)
        assertThat(service.profile(a).version).isEqualTo(1)
    }
    @Test fun `review regression oversized event version is quarantinable without mutation`() {
        val a=id()
        assertThatThrownBy { events.handle("cookie.events.account.activated.v1",event(a,version=4294967297L)) }.isInstanceOf(InvalidUserEvent::class.java)
        assertThat(owner.queryForObject("SELECT count(*) FROM profiles",Int::class.java)).isZero()
    }
    @Test fun `review regression runtime cannot erase immutable evidence or revisions`() {
        val a=activate();service.setHydration(a,UUID.randomUUID(),2000)
        listOf("nutrition_goal_versions","hydration_goal_versions","idempotency_commands","inbox_events","outbox_events").forEach { table ->
            val before=owner.queryForObject("SELECT count(*) FROM $table",Int::class.java)
            runCatching { store.jdbc.update("DELETE FROM $table") }
            assertThat(owner.queryForObject("SELECT count(*) FROM $table",Int::class.java)).describedAs(table).isEqualTo(before)
        }
    }
    @Test fun `runtime cannot rewrite tombstones event payloads or migration metadata`() {
        val a=activate()
        assertThatThrownBy { store.jdbc.update("UPDATE outbox_events SET payload='{}'") }.isInstanceOf(org.springframework.dao.DataAccessException::class.java)
        events.handle("cookie.events.account.deletion.requested.v1",event(a,"account.deletion.requested"))
        assertThatThrownBy { store.jdbc.update("DELETE FROM account_tombstones") }.isInstanceOf(org.springframework.dao.DataAccessException::class.java)
        assertThatThrownBy { store.jdbc.execute("CREATE TABLE forbidden(x integer)") }.isInstanceOf(org.springframework.dao.DataAccessException::class.java)
        assertThatThrownBy { store.jdbc.execute("DELETE FROM flyway_schema_history") }.isInstanceOf(org.springframework.dao.DataAccessException::class.java)
    }
    @Test fun `review regression runtime cannot erase immutable revisions through profile cascade`() {
        val user=activate();service.setHydration(user,UUID.randomUUID(),2000)
        val version=service.profile(user).version
        runCatching { store.jdbc.update("DELETE FROM profiles WHERE user_id=?",user) }
        assertThat(service.profile(user).version).isEqualTo(version)
        assertThat(service.hydration(user).revision).isEqualTo(1)
        assertThat(owner.queryForObject("SELECT count(*) FROM idempotency_commands WHERE user_id=?",Int::class.java,user)).isEqualTo(1)
    }
    @Test fun `review regression runtime cannot reassign profile identity`() {
        val user=activate()
        assertThatThrownBy { store.jdbc.update("UPDATE profiles SET user_id=? WHERE user_id=?",id(),user) }.isInstanceOf(org.springframework.dao.DataAccessException::class.java)
        assertThat(service.profile(user).userId).isEqualTo(user)
    }
    companion object {
        @Container @JvmStatic val postgres=PostgreSQLContainer("postgres:18-alpine").withCommand("postgres", "-c", "wal_level=logical")
    }
}
