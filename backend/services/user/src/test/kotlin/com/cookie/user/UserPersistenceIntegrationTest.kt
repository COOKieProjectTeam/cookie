package com.cookie.user

import com.cookie.contracts.assessment.AssessmentWire
import com.cookie.platform.messaging.EventEnvelope
import com.cookie.user.config.AssessmentKeys
import com.cookie.user.config.UserProperties
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.util.Date
import com.nimbusds.jose.jwk.JWKSet
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.springframework.mock.env.MockEnvironment
import tools.jackson.databind.JsonNode

import com.cookie.user.messaging.UserBroker
import com.cookie.user.messaging.UserPublisher
import com.cookie.user.messaging.UserConsumer
import org.mockito.Mockito.*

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
import java.util.concurrent.Executors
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
    private fun event(user:UUID,type:String="account.activated",id:UUID=id(),version:Long=1,locale:String?=null)=mapper.writeValueAsBytes(mapOf(
        "event_id" to id,"event_type" to type,"event_version" to version,"producer" to "identity","aggregate_type" to "account",
        "aggregate_id" to user,"occurred_at" to clock.instant(),"payload" to if(type=="account.activated") mapOf("userId" to user,"accountMetadata" to mapOf("registeredWith" to "email","locale" to locale).filterValues { it != null })
        else mapOf("accountId" to user,"deletionRequestId" to id(),"requestedAt" to clock.instant())))
    @Test fun `late registration locale updates a pristine profile but respects explicit language`() {
        val early = id()
        events.handle("cookie.events.account.activated.v1", event(early, locale = "en-US"))
        assertThat(service.profile(early).locale).isEqualTo("en")
        assertThat(service.profile(early).version).isEqualTo(1)
        val pristine = id()
        val chosen = id()
        assertThat(service.profile(pristine).locale).isEqualTo("ru")
        service.update(chosen, UUID.randomUUID(), ProfileChange(service.profile(chosen).version, locale = "ru"))
        for (user in listOf(pristine, chosen)) {
            val message = event(user, locale = "en-GB")
            repeat(2) { events.handle("cookie.events.account.activated.v1", message) }
        }
        assertThat(service.profile(pristine).locale).isEqualTo("en")
        assertThat(service.profile(pristine).version).isEqualTo(2)
        assertThat(service.profile(chosen).locale).isEqualTo("ru")
        assertThat(owner.queryForObject("SELECT count(*) FROM outbox_events WHERE user_id=?", Int::class.java, pristine)).isEqualTo(2)
    }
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
            store.event(user, "user.goal_override.changed", store.bump(user), mapOf(
                "userId" to user, "localDate" to "2026-10-23", "override" to "CHEAT_DAY"), 2)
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
        store.transactions.executeWithoutResult {
            store.lock(user)
            store.event(user, "user.goal_override.changed", store.bump(user), mapOf(
                "userId" to user, "localDate" to "2026-10-23", "override" to null), 2)
        }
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
    @Test fun concurrentExclusionUpdatesCannotLoseAChangeOrRewriteTheRevision() {
        val user = activate()
        val repo = PlanningContextRepository(store)
        val barrier = CyclicBarrier(2)
        val calls = Executors.newFixedThreadPool(2).use { pool ->
            listOf(id(), id()).map { ingredient ->
                CompletableFuture.supplyAsync({
                    barrier.await(5, TimeUnit.SECONDS)
                    runCatching { repo.replaceExclusions(user, UUID.randomUUID(), 1, setOf(ingredient), Instant.MAX) }
                }, pool)
            }.map { it.get(10, TimeUnit.SECONDS) }
        }
        assertThat(calls.mapNotNull { it.exceptionOrNull()?.message }).containsExactly("VERSION_CONFLICT")
        val winner = calls.single { it.isSuccess }.getOrThrow()
        assertThat(winner.planningRevision).isEqualTo(2)
        assertThat(repo.exclusions(user, Instant.MAX)).isEqualTo(winner)
        assertThatThrownBy { store.jdbc.update("UPDATE planning_constraints SET planning_revision=1 WHERE user_id=?", user) }
            .isInstanceOf(org.springframework.dao.DataAccessException::class.java)
        events.handle("cookie.events.account.deletion.requested.v1", event(user, "account.deletion.requested"))
        assertThat(owner.queryForObject("SELECT count(*) FROM planning_constraints WHERE user_id=?", Int::class.java, user)).isZero()
        assertThatThrownBy { repo.exclusions(user, Instant.MAX) }.hasMessage("ACCOUNT_DELETED")
    }

    @Test fun expiredPlanningAccessCannotReadWriteOrReplayAfterLockWait() {
        val user = activate()
        val repo = com.cookie.user.persistence.PlanningContextRepository(store)
        val excluded = setOf(id())
        val key = UUID.randomUUID()
        val saved = repo.replaceExclusions(user, key, 1, excluded, java.time.Instant.MAX)
        owner.dataSource!!.connection.use { blocker ->
            blocker.autoCommit = false
            blocker.prepareStatement("SELECT pg_advisory_xact_lock(?)").use {
                it.setLong(1, user.mostSignificantBits xor user.leastSignificantBits)
                it.execute()
            }
            val until = store.calendarNow().plusMillis(500)
            val attempts = listOf(
                CompletableFuture.supplyAsync { repo.exclusions(user, until) },
                CompletableFuture.supplyAsync { repo.replaceExclusions(user, key, 1, excluded, until) },
                CompletableFuture.supplyAsync { repo.replaceExclusions(user, UUID.randomUUID(), 2, emptySet(), until) },
            )
            try {
                assertThatThrownBy { attempts.first().get(150, TimeUnit.MILLISECONDS) }.isInstanceOf(TimeoutException::class.java)
                owner.query("SELECT pg_sleep_until(?)", { _, _ -> Unit }, until.atOffset(java.time.ZoneOffset.UTC))
            } finally { blocker.commit() }
            for (call in attempts) assertThatThrownBy { call.get(3, TimeUnit.SECONDS) }
                .hasRootCauseMessage("INVALID_ACCESS_TOKEN")
        }
        assertThat(repo.exclusions(user, java.time.Instant.MAX)).isEqualTo(saved)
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
    @Test fun `retired activity in cached profile is replayed as unset without rewriting evidence`() {
        val account = activate()
        val key = UUID.randomUUID()
        val patch = ProfileChange(1, locale = "en")
        val first = service.update(account, key, patch)
        owner.update("""UPDATE idempotency_commands SET response=response || '{"activityLevel":"HIGH"}'::jsonb WHERE key=?""", key)
        service.update(account, UUID.randomUUID(), ProfileChange(2, activityLevel = ActivityLevel.ACTIVE))
        assertThat(service.update(account, key, patch)).isEqualTo(first)
        assertThat(service.profile(account).activityLevel).isEqualTo(ActivityLevel.ACTIVE)
        assertThat(owner.queryForObject("SELECT response->>'activityLevel' FROM idempotency_commands WHERE key=?", String::class.java, key))
            .isEqualTo("HIGH")
    }

    @Test fun `runtime cannot reassign preferences allergies or cheat days`() {
        for (table in listOf("allergies", "diet_preferences", "daily_goal_overrides")) {
            assertThatThrownBy { store.jdbc.update("UPDATE $table SET user_id=gen_random_uuid()") }
                .describedAs(table).isInstanceOf(org.springframework.dao.DataAccessException::class.java)
        }
    }

    @Test fun `erasure locates retained events by account`() {
        val account = activate()
        owner.execute("""INSERT INTO outbox_events(event_id,user_id,event_type,aggregate_version,payload,published_at)
            SELECT gen_random_uuid(),gen_random_uuid(),'user.profile.updated',1,'{}',now() FROM generate_series(1,10000)""")
        owner.execute("ANALYZE outbox_events")
        val plan = store.jdbc.queryForList("EXPLAIN (ANALYZE) DELETE FROM outbox_events WHERE user_id=?", String::class.java, account)
        assertThat(plan.joinToString()).contains("Index Cond").doesNotContain("Seq Scan on outbox_events")
        assertThat(store.jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE user_id=?", Int::class.java, account)).isOne()
    }

    @Test fun `first read races activation and deletion without resurrection or lock upgrade`() {
        val account = id()
        fun race(vararg work: () -> Unit) {
            val barrier = CyclicBarrier(work.size)
            Executors.newFixedThreadPool(work.size).use { pool ->
                val calls = work.map { step -> pool.submit { barrier.await(5, TimeUnit.SECONDS); step() } }
                calls.forEach { it.get(10, TimeUnit.SECONDS) }
            }
        }
        race({ service.profile(account) }, { activate(account) })
        assertThat(owner.queryForObject("SELECT count(*) FROM profiles", Int::class.java)).isOne()
        assertThat(owner.queryForObject("SELECT count(*) FROM progress_source_facts", Int::class.java)).isOne()
        val other = id()
        race({
            try { service.profile(other) } catch (e: UserFailure) { assertThat(e.code).isEqualTo("ACCOUNT_DELETED") }
        }, { events.handle("cookie.events.account.deletion.requested.v1", event(other, "account.deletion.requested")) })
        activate(other)
        assertThatThrownBy { service.profile(other) }.hasMessage("ACCOUNT_DELETED")
        assertThat(owner.queryForObject("SELECT count(*) FROM profiles", Int::class.java)).isOne()
        assertThat(owner.queryForObject("SELECT count(*) FROM progress_source_facts", Int::class.java)).isOne()
    }

    @Test fun `direct SQL admits only one contender for the last slot of an account month`() {
        val account = activate()
        val insert = """INSERT INTO daily_goal_overrides(id,user_id,local_date,unlimited_calories,type,slot_no)
            VALUES (?,?,?,true,'CHEAT_DAY',?)"""
        for (slot in 1..2) owner.update(insert, id(), account, LocalDate.of(2026, 3, slot), slot)
        val barrier = CyclicBarrier(2)
        val errors = Executors.newFixedThreadPool(2).use { pool ->
            val calls = listOf("2026-03-08", "2026-03-31").map { day ->
                pool.submit<Throwable?> {
                    runCatching {
                        TransactionTemplate(DataSourceTransactionManager(owner.dataSource!!)).executeWithoutResult {
                            barrier.await(5, TimeUnit.SECONDS)
                            owner.update(insert, id(), account, LocalDate.parse(day), 3)
                        }
                    }.exceptionOrNull()
                }
            }
            calls.mapNotNull { it.get(10, TimeUnit.SECONDS) }
        }
        assertThat(errors.single()).isInstanceOf(org.springframework.dao.DuplicateKeyException::class.java)
        assertThat(owner.queryForList("SELECT slot_no FROM daily_goal_overrides WHERE user_id=? ORDER BY slot_no",
            Int::class.java, account)).containsExactly(1, 2, 3)
        val day = LocalDate.parse("2026-04-01")
        assertThatThrownBy { store.jdbc.update(insert, id(), account, day, 3) }
            .isInstanceOf(org.springframework.dao.DataAccessException::class.java)
        assertThat(owner.update(insert, id(), account, day, 3)).isOne()
        assertThat(owner.update(insert, id(), activate(), LocalDate.parse("2026-03-08"), 3)).isOne()
        val key = UUID.randomUUID()
        service.setHydration(account, key, 1800)
        assertThatThrownBy { service.setHydration(account, key, 1900) }.hasMessage("IDEMPOTENCY_CONFLICT")
    }

    private val crypto by lazy { RSAKeyGenerator(2048).keyID("test").generate() }
    private val signer by lazy { ECKeyGenerator(Curve.P_256).keyID("signer").generate() }
    @org.junit.jupiter.api.io.TempDir lateinit var testDirectory: Path

    private fun acceptance(target: JdbcUserStore = store, withEncryption: Boolean = true): GoalAcceptanceService {
        val props = UserProperties().apply {
            healthReceiptKeys = testDirectory.resolve("verify.json").also {
                java.nio.file.Files.writeString(it, JWKSet(signer.toPublicJWK()).toString())
            }.toString()
            if (withEncryption) healthEncryptionKeys = testDirectory.resolve("encrypt.json").also {
                java.nio.file.Files.writeString(it, JWKSet(crypto.toPublicJWK()).toString())
            }.toString()
        }
        return GoalAcceptanceService(target, AssessmentKeys(props, MockEnvironment().apply { setActiveProfiles("test") }))
    }

    private fun questionnaire(purpose: String = "INITIAL", profile: Long = 1, revision: Long = 0) =
        mapper.readTree("""{"sex":"MALE","birthDate":"1990-01-01","heightCm":170,"activity":"ACTIVE",
            "timezone":"America/New_York","macroProfile":"BALANCED","foodRestrictions":[],"allergies":["MILK"],
            "dietStyles":[],"weeklyChangeKg":0,"purpose":"$purpose","profileVersion":$profile,"goalRevision":$revision,
            "currentWeightKg":70,"measuredAt":"2026-10-22T19:00:00Z","measurementOffsetMinutes":-240,
            "standardAdultPolicyApplies":false}""") as tools.jackson.databind.node.ObjectNode

    private fun sign(
        user: UUID, input: JsonNode, nonce: UUID = UUID.randomUUID(), kid: String? = signer.keyID,
        change: JWTClaimsSet.Builder.() -> Unit = {},
    ): String {
        val now = clock.instant()
        val date = now.atZone(ZoneId.of(input.path("timezone").asString())).toLocalDate()
        val result = mapper.readTree("""{"outcome":"NO_CALORIE_GOAL","reason":"OUTSIDE_POLICY_SCOPE",
            "policyVersion":"test","assessmentDate":"$date","waterMl":1500}""")
        val claims = JWTClaimsSet.Builder().issuer("health").audience("user-goal-acceptance")
            .subject(user.toString()).jwtID(nonce.toString())
            .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(1800)))
            .claim("purpose", input.path("purpose").asString())
            .claim("profileVersion", input.path("profileVersion").longValue())
            .claim("goalRevision", input.path("goalRevision").longValue())
            .claim("timezone", input.path("timezone").asString())
            .claim("assessmentDate", date.toString()).claim("policyVersion", "test")
            .claim("inputHash", AssessmentWire.hash(mapper, input, nonce))
            .claim("resultHash", AssessmentWire.hash(mapper, result, nonce))
            .claim("assessmentJson", mapper.writeValueAsString(result))
        if (input.path("purpose").asString() == "INITIAL") {
            claims.claim("initialWeightHash", AssessmentWire.hash(mapper, AssessmentWire.weightInput(input), nonce))
        }
        return SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType(AssessmentWire.TYPE))
            .keyID(kid).build(), claims.apply(change).build()).apply { sign(ECDSASigner(signer)) }.serialize()
    }

    @Test fun onboardingBeforeActivationPreservesTheRegistrationLocaleUnlessExplicitlyChosen() {
        val goals = acceptance()
        for (explicit in listOf(false, true)) for (editTimezone in listOf(false, true)) {
            val user = id()
            val bootstrapped = service.profile(user)
            if (explicit) service.update(user, UUID.randomUUID(), ProfileChange(bootstrapped.version, locale = "ru"))
            val input = questionnaire(profile = service.profile(user).version)
            goals.accept(user, UUID.randomUUID(), "INITIAL", sign(user, input), input)
            if (editTimezone) service.update(user, UUID.randomUUID(),
                ProfileChange(service.profile(user).version, timezone = "Asia/Tokyo"))
            val activation = event(user, locale = "en-GB")
            repeat(2) { events.handle("cookie.events.account.activated.v1", activation) }
            val profile = service.profile(user)
            assertThat(profile.locale).isEqualTo(if (explicit) "ru" else "en")
            assertThat(profile.onboardingCompleted).isTrue()
            if (editTimezone) assertThat(profile.timezone).isEqualTo("Asia/Tokyo")
            assertThat(profile.version).isEqualTo(if (editTimezone) 4L else 3L)
        }
    }

    @Test fun assessmentSizeRejectsOversizedEncryptionKeyOnRotationAndKeepsTheCommandRetryable() {
        val goals = acceptance()
        val user = activate()
        val input = questionnaire()
        val receipt = sign(user, input)
        val key = UUID.randomUUID()
        val keys = testDirectory.resolve("encrypt.json")
        val original = java.nio.file.Files.readString(keys)
        val rotated = mapper.readTree(original)
        (rotated.path("keys")[0] as tools.jackson.databind.node.ObjectNode).put("kid", "x".repeat(47_100))
        java.nio.file.Files.writeString(keys, rotated.toString())
        fun accept() = goals.accept(user, key, "INITIAL", receipt, input)
        assertThatThrownBy { accept() }.isInstanceOf(UserFailure::class.java)
            .hasMessage("ASSESSMENT_KEY_UNAVAILABLE").hasFieldOrPropertyWithValue("status", 503)
        assertThat(service.profile(user).onboardingCompleted).isFalse()
        for (table in listOf("accepted_goal_versions", "idempotency_commands", "hydration_goal_versions")) {
            assertThat(owner.queryForObject("SELECT count(*) FROM $table", Int::class.java)).describedAs(table).isZero()
        }
        assertThat(owner.queryForList("SELECT event_type FROM outbox_events", String::class.java))
            .containsExactly("user.profile.updated")
        assertThat(owner.queryForList("SELECT source_seq FROM progress_source_facts", Long::class.java)).containsExactly(1L)
        java.nio.file.Files.writeString(keys, original)
        assertThat(accept().path("onboardingCompleted").asBoolean()).isTrue()
    }

    @Test fun assessmentSizeCountsTheWholeWeightEnvelopeBeforeCommit() {
        val user = activate()
        val receiptId = id()
        fun payload(length: Int) = mapOf("accountId" to user, "receiptId" to receiptId, "encryptedPayload" to "a".repeat(length))
        val type = AssessmentWire.INITIAL_WEIGHT
        val empty = EventEnvelope(id(), type, 1, clock.instant(), "user", "user", user.toString(), mapper.valueToTree(payload(0)), 2L)
        val capacity = 65_536 - mapper.writeValueAsBytes(empty).size
        fun enqueue(length: Int) = store.transactions.executeWithoutResult { store.event(user, type, 2L, payload(length)) }
        enqueue(capacity)
        assertThatThrownBy { enqueue(capacity + 1) }.isInstanceOf(UserFailure::class.java).hasMessage("SERVICE_UNAVAILABLE")
            .hasFieldOrPropertyWithValue("status", 503)
        assertThat(owner.queryForObject("SELECT count(*) FROM outbox_events WHERE event_type=?", Int::class.java, type)).isOne()
    }

    @Test fun `missing receipt key id conflicts while an unknown key can be retried`() {
        val goals = acceptance()
        val user = activate()
        val input = questionnaire()
        for ((kid, code) in listOf("rotating" to "ASSESSMENT_KEY_UNAVAILABLE", null to "NEEDS_NEW_PREVIEW")) {
            val receipt = sign(user, input, kid = kid)
            assertThatThrownBy { goals.accept(user, UUID.randomUUID(), "INITIAL", receipt, input) }.hasMessage(code)
        }
    }

    @Test fun `invalid signed preview old receipt changed inputs or stale versions cannot create effects`() {
        val goals = acceptance()
        val user = activate()
        val input = questionnaire()
        val receipt = sign(user, input)
        fun denied(token: String, data: JsonNode = input, purpose: String = "INITIAL") {
            assertThatThrownBy { goals.accept(user, UUID.randomUUID(), purpose, token, data) }
                .hasMessage("NEEDS_NEW_PREVIEW")
        }
        denied(sign(id(), input))
        denied(receipt, questionnaire().put("currentWeightKg", 71))
        denied(receipt, purpose = "RECALC")
        denied(sign(user, input) { claim("assessmentJson", null) })
        denied(sign(user, input) { claim("resultHash", "wrong") })
        denied(sign(user, input) { claim("initialWeightHash", "wrong") })
        denied(sign(user, input) { expirationTime(Date.from(clock.instant())) })
        val wrongRevision = questionnaire(revision = 2)
        denied(sign(user, wrongRevision), wrongRevision)
        val invalidDay = questionnaire().put("measurementOffsetMinutes", -60).put("measuredAt", "0001-01-01T00:00:00Z")
        assertThatThrownBy { goals.accept(user, UUID.randomUUID(), "INITIAL", sign(user, invalidDay), invalidDay) }
            .hasMessage("INVALID_REQUEST")
        service.update(user, UUID.randomUUID(), ProfileChange(1, locale = "en"))
        denied(receipt)
        assertThat(service.profile(user).onboardingCompleted).isFalse()
        assertThat(owner.queryForList("SELECT event_type FROM outbox_events", String::class.java))
            .containsExactly("user.profile.updated", "user.profile.updated")
        assertThat(owner.queryForObject("SELECT count(*) FROM accepted_goal_versions", Int::class.java)).isZero()
    }

    @Test fun `one synchronous acceptance survives rollback retries midnight and manual hydration`() {
        val user = activate()
        val water = service.setHydration(user, UUID.randomUUID(), 2300)
        service.update(user, UUID.randomUUID(), ProfileChange(1, locale = "en"))
        val input = questionnaire(profile = 2)
        val key = UUID.randomUUID()
        val receipt = sign(user, input)
        val goals = acceptance()
        fun accept(service: GoalAcceptanceService) = service.accept(user, key, "INITIAL", receipt, input)
        assertThatThrownBy { accept(acceptance(withEncryption = false)) }.hasMessage("ASSESSMENT_KEY_UNAVAILABLE")
        assertThatThrownBy { store.transactions.executeWithoutResult {
            accept(goals)
            error("before commit")
        } }.hasMessage("before commit")
        assertThat(service.profile(user).onboardingCompleted).isFalse()
        assertThat(owner.queryForList("SELECT event_type FROM outbox_events", String::class.java))
            .doesNotContain(AssessmentWire.INITIAL_WEIGHT, "user.goal.changed")
        val result = accept(goals)
        assertThat(result.path("onboardingCompleted").asBoolean()).isTrue()
        assertThat(result.path("outcome").asString()).isEqualTo("NO_CALORIE_GOAL")
        assertThat(result.path("reason").asString()).isEqualTo("OUTSIDE_POLICY_SCOPE")
        assertThat(result.path("goalRevision").longValue()).isOne()
        assertThat(result.path("hydrationRevision").longValue()).isEqualTo(water.revision)
        assertThat(service.profile(user).allergies).containsExactly(Allergen.MILK)
        assertThat(service.profile(user).locale).isEqualTo("en")
        assertThat(service.profile(user).version).isEqualTo(3)
        val payload = owner.queryForObject("SELECT payload::text FROM outbox_events WHERE event_type=?",
            String::class.java, AssessmentWire.INITIAL_WEIGHT)!!
        assertThat(payload).doesNotContain(receipt, "currentWeightKg", "MILK")
        val command = AssessmentWire.decrypt(listOf(crypto), mapper.readTree(payload).path("encryptedPayload").asString(), mapper)
        assertThat(command.path("weight")).isEqualTo(AssessmentWire.weightInput(input))
        assertThat(command.path("receipt").asString()).isEqualTo(receipt)
        assertThat(command.has("input")).isFalse()
        // The accepted zone is still on the previous local date. The manual
        // target remains intact and becomes eligible at its own local midnight.
        assertThatThrownBy { service.hydration(user) }.hasMessage("GOAL_NOT_FOUND")
        val midnight = Clock.fixed(Instant.parse("2026-10-23T04:00:00Z"), ZoneOffset.UTC)
        val later = JdbcUserStore(store.jdbc, store.transactions, mapper, midnight)
        assertThat(later.hydration(user)).isEqualTo(water)
        assertThat(accept(acceptance(later))).isEqualTo(mapper.readTree(result.toString()))
        assertThatThrownBy { goals.accept(user, key, "INITIAL", receipt, questionnaire()) }
            .hasMessage("IDEMPOTENCY_CONFLICT")
        assertThat(owner.queryForList("SELECT source_seq FROM progress_source_facts ORDER BY source_seq", Long::class.java))
            .containsExactly(1L, 2L, 3L, 4L, 5L)
        assertThat(owner.queryForObject("SELECT count(DISTINCT xmin::text) FROM progress_source_facts WHERE source_seq>=4",
            Int::class.java)).isOne()
        fun at(instant: String) = AcceptedGoalHistory(JdbcUserStore(store.jdbc, store.transactions, mapper,
            Clock.fixed(Instant.parse(instant), ZoneOffset.UTC))).current(user)
        assertThat(at("2026-10-22T03:59:59Z").path("revision").asLong()).isZero()
        assertThat(at("2026-10-22T04:00:00Z").path("revision").asLong()).isOne()
        assertThat(AcceptedGoalHistory(store).page(user, null, 10).path("items").size()).isOne()
        assertThatThrownBy { store.jdbc.update("DELETE FROM accepted_goal_versions") }
            .isInstanceOf(org.springframework.dao.DataAccessException::class.java)
        events.handle("cookie.events.account.deletion.requested.v1", event(user, "account.deletion.requested"))
        assertThatThrownBy { accept(goals) }.hasMessage("ACCOUNT_DELETED")
        for (table in listOf("accepted_goal_versions", "idempotency_commands", "progress_source_facts", "outbox_events")) {
            assertThat(owner.queryForObject("SELECT count(*) FROM $table", Int::class.java)).describedAs(table).isZero()
        }
    }

    @Test fun `concurrent retries commit each version once and only onboarding enqueues a weight`() {
        val user = activate()
        val goals = acceptance()
        val input = questionnaire()
        val receipt = sign(user, input)
        val key = UUID.randomUUID()
        val copies = List(4) { CompletableFuture.supplyAsync { goals.accept(user, key, "INITIAL", receipt, input) } }
        assertThat(copies.map { mapper.readTree(it.get(10, TimeUnit.SECONDS).toString()) }.distinct()).hasSize(1)
        assertThatThrownBy { goals.accept(user, UUID.randomUUID(), "INITIAL", receipt, input) }.hasMessage("NEEDS_NEW_PREVIEW")
        assertThat(service.hydration(user).targetMl).isEqualTo(1500)
        val recalc = questionnaire("RECALC", 2, 1)
        val recalculations = acceptance(withEncryption = false)
        val receipts = List(2) { sign(user, recalc) }
        val results = receipts.map { token -> CompletableFuture.supplyAsync {
            runCatching { recalculations.accept(user, UUID.randomUUID(), "RECALC", token, recalc) }
        } }.map { it.get(10, TimeUnit.SECONDS) }
        assertThat(results.single { it.isSuccess }.getOrThrow().path("goalRevision").longValue()).isEqualTo(2)
        assertThat(results.single { it.isFailure }.exceptionOrNull()).hasMessage("NEEDS_NEW_PREVIEW")
        assertThat(owner.queryForObject("SELECT count(*) FROM accepted_goal_versions", Int::class.java)).isEqualTo(2)
        assertThat(owner.queryForObject("SELECT count(*) FROM hydration_goal_versions", Int::class.java)).isOne()
        assertThat(owner.queryForObject("SELECT count(*) FROM outbox_events WHERE event_type=?", Int::class.java,
            AssessmentWire.INITIAL_WEIGHT)).isOne()
    }

    @Test fun `publisher interrupt stops the batch and leaves the claim for lease recovery`() {
        activate()
        activate()
        val broker = mock(UserBroker::class.java)
        val connection = mock(io.nats.client.Connection::class.java)
        val stream = mock(io.nats.client.JetStream::class.java)
        `when`(broker.connection()).thenReturn(connection)
        `when`(connection.jetStream(any(io.nats.client.JetStreamOptions::class.java))).thenReturn(stream)
        doAnswer {
            Thread.currentThread().interrupt()
            throw java.io.IOException("publish interrupted", InterruptedException())
        }.`when`(stream).publish(anyString(), any(io.nats.client.impl.Headers::class.java), any(ByteArray::class.java))
        val publisher = UserPublisher(broker, store, UserProperties(), SimpleMeterRegistry())
        try {
            publisher.poll()
            assertThat(Thread.interrupted()).isTrue()
        } finally { Thread.interrupted() }
        assertThat(owner.queryForList("SELECT attempt_count FROM outbox_events ORDER BY attempt_count", Int::class.java))
            .containsExactly(0, 1)
        assertThat(owner.queryForObject("SELECT count(claim_id) FROM outbox_events", Int::class.java)).isOne()
    }

    @Test fun `lost lease never counts as published and release failure is observable`() {
        val broker = mock(UserBroker::class.java)
        val connection = mock(io.nats.client.Connection::class.java)
        val stream = mock(io.nats.client.JetStream::class.java)
        `when`(broker.connection()).thenReturn(connection)
        `when`(connection.jetStream(any(io.nats.client.JetStreamOptions::class.java))).thenReturn(stream)
        activate()
        activate()
        val metrics = SimpleMeterRegistry()
        var calls = 0
        doAnswer {
            if (++calls == 1) {
                owner.update("UPDATE outbox_events SET claim_id=gen_random_uuid() WHERE claim_id IS NOT NULL")
                null
            } else {
                owner.execute("REVOKE UPDATE(last_error) ON outbox_events FROM user_app")
                throw java.io.IOException("broker unavailable")
            }
        }.`when`(stream).publish(anyString(), any(io.nats.client.impl.Headers::class.java), any(ByteArray::class.java))
        try { UserPublisher(broker, store, UserProperties(), metrics).poll() }
        finally { owner.execute("SELECT user_apply_runtime_grants()") }
        assertThat(calls).isEqualTo(2)
        assertAll(
            { assertThat(metrics.counter("cookie.user.outbox.published").count()).isZero() },
            { assertThat(metrics.counter("cookie.user.outbox.recovery.failures").count()).isEqualTo(1.0) },
        )
    }

    @Test fun `failed quarantine is observable and never acknowledges the message`() {
        val metrics = SimpleMeterRegistry()
        val consumer = UserConsumer(mock(UserBroker::class.java), UserProperties(), events, store, metrics)
        val message = mock(io.nats.client.Message::class.java)
        val metadata = mock(io.nats.client.impl.NatsJetStreamMetaData::class.java)
        `when`(message.subject).thenReturn("cookie.events.account.activated.v1")
        `when`(message.data).thenReturn("broken".toByteArray())
        `when`(message.metaData()).thenReturn(metadata)
        `when`(metadata.deliveredCount()).thenReturn(2L)
        owner.execute("REVOKE INSERT(reason) ON message_quarantine FROM user_app")
        try { consumer.consume(message) } finally { owner.execute("SELECT user_apply_runtime_grants()") }
        verify(message, never()).ack()
        verify(message).nakWithDelay(any(Duration::class.java))
        assertThat(metrics.counter("cookie.user.inbox.recovery.failures").count()).isEqualTo(1.0)
    }

    companion object {
        @Container @JvmStatic val postgres=PostgreSQLContainer("postgres:18-alpine").withCommand("postgres", "-c", "wal_level=logical")
    }
}
