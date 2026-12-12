package com.cookie.user

import com.cookie.contracts.assessment.AssessmentWire
import com.cookie.user.config.AssessmentKeys
import com.cookie.user.config.UserProperties
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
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
import com.nimbusds.jose.EncryptionMethod
import com.nimbusds.jose.JWEAlgorithm
import com.nimbusds.jose.JWEHeader
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.RSAEncrypter
import java.nio.file.Files
import org.junit.jupiter.api.io.TempDir
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionTimedOutException
import tools.jackson.databind.node.ObjectNode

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

    private fun testKeys(properties: UserProperties = UserProperties()) =
        AssessmentKeys(properties, MockEnvironment().apply { setActiveProfiles("test") })

    @Test
    fun transactionTimeoutDuringRetryDoesNotBlockAnotherAccount() {
        val first = activate()
        val second = activate()
        for (account in listOf(first, second)) {
            owner.update("""INSERT INTO goal_attempts(id,user_id,purpose,receipt_id,intent_hash,result_hash,accepted_at,
                effective_from,encrypted_command,encrypted_input,next_retry_at)
                VALUES (?,?,'INITIAL',?,'intent','result',now(),CURRENT_DATE,'cmd','input',now()-interval '1 minute')""",
                id(), account, id())
        }
        owner.update("UPDATE goal_attempts SET next_retry_at=now()-interval '2 minutes' WHERE user_id=?", first)
        val manager = object : DataSourceTransactionManager(requireNotNull(store.jdbc.dataSource)) {
            var failOnce = true
            override fun doBegin(transaction: Any, definition: TransactionDefinition) {
                if (failOnce) {
                    failOnce = false
                    throw TransactionTimedOutException("synthetic transaction timeout")
                }
                super.doBegin(transaction, definition)
            }
        }
        val keys = testKeys()
        val registry = SimpleMeterRegistry()
        GoalAttempts(JdbcUserStore(store.jdbc, TransactionTemplate(manager), mapper, clock), keys, registry).retry()
        assertThat(registry.get("cookie.user.goal_attempt.retry_failures").counter().count()).isEqualTo(1.0)
        assertThat(owner.queryForList("SELECT user_id FROM goal_attempts WHERE next_retry_at>now()", UUID::class.java))
            .containsExactly(second)
    }

    @Test
    fun malformedResultIsPermanentAndDoesNotBlockCorrectedDelivery(@TempDir dir: Path) {
        val user = activate()
        val attempt = id()
        val receipt = id()
        owner.update("""INSERT INTO goal_attempts(id,user_id,purpose,receipt_id,intent_hash,result_hash,accepted_at,
            effective_from,encrypted_command,encrypted_input) VALUES (?,?,'INITIAL',?,'intent','result',now(),CURRENT_DATE,'cmd','input')""",
            attempt, user, receipt)
        val key = RSAKeyGenerator(2048).keyID("user").generate()
        val properties = UserProperties().apply {
            assessmentDecryptionKeys = Files.writeString(dir.resolve("own"),
                JWKSet(key).toString(false)).toString()
        }
        val keys = testKeys(properties)
        val attempts = GoalAttempts(store, keys, SimpleMeterRegistry())
        val eventId = id()
        fun deliver(ciphertext: String) = attempts.consume(GoalAttempts.SUBJECT, mapper.writeValueAsBytes(mapOf(
            "event_id" to eventId, "event_type" to "health.goal_assessment.resolved", "event_version" to 1,
            "aggregate_version" to 1, "producer" to "health", "aggregate_type" to "goal_attempt", "aggregate_id" to attempt,
            "occurred_at" to clock.instant(), "payload" to mapOf("accountId" to user, "attemptId" to attempt, "encryptedPayload" to ciphertext),
        )))
        val header = JWEHeader.Builder(JWEAlgorithm.RSA_OAEP_256,
            EncryptionMethod.A256GCM).keyID(key.keyID).contentType("application/json").build()
        val bad = JWEObject(header, Payload("{"))
        bad.encrypt(RSAEncrypter(key.toPublicJWK()))
        val malformed = mapper.readTree("""{"attemptId":{}}""")
        val wrongShape = AssessmentWire.encrypt(key.toPublicJWK(), malformed)
        assertAll(
            { assertThatThrownBy { deliver(bad.serialize()) }.isInstanceOf(InvalidUserEvent::class.java) },
            { assertThatThrownBy { deliver(wrongShape) }.isInstanceOf(InvalidUserEvent::class.java) },
        )
        val correction = mapper.valueToTree<JsonNode>(mapOf("accountId" to user, "attemptId" to attempt,
            "receiptId" to receipt, "resultHash" to "result", "outcome" to "NEEDS_NEW_PREVIEW"))
        deliver(AssessmentWire.encrypt(key.toPublicJWK(), correction))
        assertThat(attempts.read(user, attempt).path("status").asString()).isEqualTo("NEEDS_NEW_PREVIEW")
    }
    @Test
    fun assessmentResultRequiresValidWireAndAggregateVersionsBeforeInbox() {
        val keys = testKeys()
        val attempts = GoalAttempts(store, keys, SimpleMeterRegistry())
        val attempt = id()
        val event = mapper.valueToTree<ObjectNode>(mapOf(
            "event_id" to id(), "event_type" to "health.goal_assessment.resolved", "event_version" to 1,
            "producer" to "health", "aggregate_type" to "goal_attempt", "aggregate_id" to attempt,
            "occurred_at" to clock.instant(), "payload" to mapOf("accountId" to id(), "attemptId" to attempt, "encryptedPayload" to "fixture"),
        ))
        fun consume() = attempts.consume("cookie.events.health.goal_assessment.resolved.v1", mapper.writeValueAsBytes(event))
        assertThatThrownBy { consume() }.isInstanceOf(InvalidUserEvent::class.java)
        event.put("aggregate_version", 1).put("event_version", "18446744073709551617".toBigInteger())
        assertThatThrownBy { consume() }.isInstanceOf(InvalidUserEvent::class.java)
        assertThat(owner.queryForObject("SELECT count(*) FROM inbox_events", Int::class.java)).isZero()
        event.put("event_version", 1)
        consume()
        assertThat(owner.queryForObject("SELECT count(*) FROM inbox_events", Int::class.java)).isOne()
    }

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
    @Test fun `legacy override command replays cannot restore or delete a replacement`() {
        val account = activate()
        val date = LocalDate.parse("2026-03-08")
        val key = UUID.randomUUID()
        val cheat = OverrideCommand(OverrideType.CHEAT_DAY, unlimitedCalories = true)
        val original = service.setOverride(account, key, date, cheat)
        service.deleteOverride(account, key, date)
        // V003 used these names with exactly the same canonical fingerprints.
        owner.update("UPDATE idempotency_commands SET operation=replace(operation, 'cheat-day:', 'override:') WHERE user_id=?", account)
        val replay = service.setOverride(account, key, date, cheat)
        val count = owner.queryForObject("SELECT count(*) FROM daily_goal_overrides", Int::class.java)
        val replacement = service.setOverride(account, UUID.randomUUID(), date, cheat)
        service.deleteOverride(account, key, date)
        assertAll(
            { assertThat(replay).isEqualTo(original) },
            { assertThat(count).isZero() },
            { assertThat(service.override(account, date)).isEqualTo(replacement) },
            { assertThat(owner.queryForObject("SELECT count(*) FROM outbox_events", Int::class.java)).isEqualTo(4) },
        )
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

    @Test fun `monthly uniqueness holds even for direct competing SQL and is scoped to the account`() {
        val account = activate()
        val barrier = CyclicBarrier(2)
        val errors = Executors.newFixedThreadPool(2).use { pool ->
            val calls = listOf("2026-03-08", "2026-03-31").map { day ->
                pool.submit<Throwable?> {
                    runCatching {
                        store.transactions.executeWithoutResult {
                            barrier.await(5, TimeUnit.SECONDS)
                            store.jdbc.update("""INSERT INTO daily_goal_overrides(id,user_id,local_date,unlimited_calories,type)
                                VALUES (?,?,?,true,'CHEAT_DAY')""", id(), account, LocalDate.parse(day))
                        }
                    }.exceptionOrNull()
                }
            }
            calls.mapNotNull { it.get(10, TimeUnit.SECONDS) }
        }
        assertThat(errors.single()).isInstanceOf(org.springframework.dao.DuplicateKeyException::class.java)
        val value = OverrideCommand(OverrideType.CHEAT_DAY, unlimitedCalories = true)
        service.setOverride(account, UUID.randomUUID(), LocalDate.parse("2026-04-01"), value)
        service.setOverride(activate(), UUID.randomUUID(), LocalDate.parse("2026-03-08"), value)
        val key = UUID.randomUUID()
        service.setHydration(account, key, 1800)
        assertThatThrownBy { service.setHydration(account, key, 1900) }.hasMessage("IDEMPOTENCY_CONFLICT")
    }

    private val crypto by lazy { RSAKeyGenerator(2048).keyID("test").generate() }
    private val registry = SimpleMeterRegistry()
    private fun attempts(target: JdbcUserStore = store): GoalAttempts {
        val keys = AssessmentKeys(UserProperties().apply {
            assessmentDecryptionKeys = testDirectory.resolve("fixture.json").also {
                java.nio.file.Files.writeString(it, JWKSet(crypto).toString(false))
            }.toString()
        }, MockEnvironment().apply { setActiveProfiles("test") })
        return GoalAttempts(target, keys, registry)
    }
    @org.junit.jupiter.api.io.TempDir lateinit var testDirectory: Path

    private inner class Pending {
        val user = activate()
        val attempt = id()
        val receipt = UUID.randomUUID()
        val weight = UUID.randomUUID()
        val assessment = mapper.readTree("""{"outcome":"NO_CALORIE_GOAL","reason":"OUTSIDE_POLICY_SCOPE","policyVersion":"test"}""")
        val hash = AssessmentWire.hash(mapper, assessment, receipt)
        init {
            val input = mapper.readTree("""{"sex":"MALE","birthDate":"1990-01-01","heightCm":170,"activity":"ACTIVE",
                "timezone":"America/New_York","macroProfile":"BALANCED","foodRestrictions":[],"allergies":["MILK"],
                "dietStyles":[],"weeklyChangeKg":0}""")
            owner.update("""INSERT INTO goal_attempts(id,user_id,purpose,receipt_id,intent_hash,result_hash,accepted_at,
                effective_from,encrypted_input,encrypted_command,next_retry_at)
                VALUES (?,?,'INITIAL',?,'test',?,now(),DATE '2026-03-09',?,'test-command',now())""",
                attempt, user, receipt, hash, AssessmentWire.encrypt(crypto.toPublicJWK(), input))
        }
        fun result(weightId: Any = weight) = AssessmentWire.encrypt(crypto.toPublicJWK(), mapper.valueToTree<JsonNode>(mapOf(
            "accountId" to user, "attemptId" to attempt, "receiptId" to receipt, "resultHash" to hash,
            "initialWeightId" to weightId, "outcome" to "NO_CALORIE_GOAL", "assessment" to assessment,
        )))
        fun envelope(encrypted: String, extra: Map<String,Any> = emptyMap()) = mapper.writeValueAsBytes(mapOf(
            "event_id" to id(), "event_type" to AssessmentWire.RESULT, "event_version" to 1,
            "occurred_at" to clock.instant(), "producer" to "health", "aggregate_type" to "goal_attempt",
            "aggregate_id" to attempt, "aggregate_version" to 1,
            "payload" to mapOf("accountId" to user, "attemptId" to attempt, "encryptedPayload" to encrypted),
        ) + extra)
    }

    @Test fun `invalid health results roll back inbox and allow a later valid completion`() {
        val pending = Pending()
        val goals = attempts()
        val valid = pending.result()
        val invalid = listOf(
            pending.envelope(valid, mapOf("aggregate_version" to 0)),
            pending.envelope(valid, mapOf("event_id" to "1-1-4000-8000-1")),
            pending.envelope(""),
            pending.envelope(AssessmentWire.encrypt(crypto.toPublicJWK(), mapper.createArrayNode())),
            pending.envelope(pending.result("bad-id")),
            pending.envelope(AssessmentWire.encrypt(crypto.toPublicJWK(), mapper.readTree("""{"attemptId":{}}"""))),
            pending.envelope(AssessmentWire.encrypt(com.nimbusds.jose.jwk.RSAKey.Builder(crypto.toPublicJWK())
                .keyID(null).build(), mapper.createObjectNode())),
        )
        Assertions.assertAll(invalid.map { bytes -> org.junit.jupiter.api.function.Executable {
            // Isolate each case even if a broken handler commits a result.
            store.transactions.executeWithoutResult { tx ->
                tx.setRollbackOnly()
                assertThatThrownBy { goals.consume(GoalAttempts.SUBJECT, bytes) }.isInstanceOf(InvalidUserEvent::class.java)
            }
        } })
        assertThat(owner.queryForObject("SELECT count(*) FROM inbox_events WHERE event_type=?", Int::class.java, AssessmentWire.RESULT)).isZero()
        val rotating = com.nimbusds.jose.jwk.RSAKey.Builder(crypto.toPublicJWK()).keyID("rotating").build()
        assertThatThrownBy {
            goals.consume(GoalAttempts.SUBJECT, pending.envelope(AssessmentWire.encrypt(rotating, mapper.createObjectNode())))
        }.isInstanceOf(com.cookie.contracts.assessment.AssessmentKeyUnavailable::class.java)
        goals.consume(GoalAttempts.SUBJECT, pending.envelope(valid))
        assertThat(goals.read(pending.user, pending.attempt).path("status").asString()).isEqualTo("COMPLETED")
    }

    @Test fun `missing receipt key id conflicts while an unknown key can be retried`() {
        val user = activate()
        val signer = com.nimbusds.jose.jwk.gen.ECKeyGenerator(com.nimbusds.jose.jwk.Curve.P_256).keyID("current").generate()
        val props = UserProperties().apply {
            healthReceiptKeys = testDirectory.resolve("verify.json").also {
                java.nio.file.Files.writeString(it, JWKSet(signer.toPublicJWK()).toString())
            }.toString()
        }
        val goals = GoalAttempts(store, AssessmentKeys(props, MockEnvironment().apply { setActiveProfiles("test") }), registry)
        for ((kid, code) in listOf("rotating" to "ASSESSMENT_KEY_UNAVAILABLE", null to "NEEDS_NEW_PREVIEW")) {
            val receipt = com.nimbusds.jwt.SignedJWT(com.nimbusds.jose.JWSHeader.Builder(com.nimbusds.jose.JWSAlgorithm.ES256)
                .type(com.nimbusds.jose.JOSEObjectType(AssessmentWire.TYPE)).keyID(kid).build(),
                com.nimbusds.jwt.JWTClaimsSet.Builder().build())
            receipt.sign(com.nimbusds.jose.crypto.ECDSASigner(signer))
            assertThatThrownBy { goals.accept(user, UUID.randomUUID(), "INITIAL", receipt.serialize(), mapper.createObjectNode()) }
                .hasMessage(code)
        }
    }

    @Test fun `one completion survives rollback redelivery DST midnight and manual hydration`() {
        val pending = Pending()
        val goals = attempts()
        val user = pending.user
        val water = service.setHydration(user, UUID.randomUUID(), 2300)
        assertThatThrownBy { service.update(user, UUID.randomUUID(), ProfileChange(1, allergies = emptySet())) }
            .hasMessage("ATTEMPT_IN_PROGRESS")
        service.update(user, UUID.randomUUID(), ProfileChange(1, locale = "en"))
        val encrypted = pending.result()
        val event = pending.envelope(encrypted)
        assertThatThrownBy { store.transactions.executeWithoutResult {
            goals.consume(GoalAttempts.SUBJECT, event)
            error("before commit")
        } }.hasMessage("before commit")
        assertThat(service.profile(user).onboardingCompleted).isFalse()
        goals.consume(GoalAttempts.SUBJECT, event)
        goals.consume(GoalAttempts.SUBJECT, event)
        goals.consume(GoalAttempts.SUBJECT, pending.envelope(encrypted))
        assertThat(service.profile(user).locale).isEqualTo("en")
        assertThat(service.profile(user).version).isEqualTo(3)
        // The accepted zone is still on the previous local date. The manual
        // target remains intact and becomes eligible at its own local midnight.
        assertThatThrownBy { service.hydration(user) }.hasMessage("GOAL_NOT_FOUND")
        val midnight = Clock.fixed(Instant.parse("2026-10-23T04:00:00Z"), ZoneOffset.UTC)
        assertThat(JdbcUserStore(store.jdbc, store.transactions, mapper, midnight).hydration(user)).isEqualTo(water)
        assertThat(owner.queryForList("SELECT source_seq FROM progress_source_facts ORDER BY source_seq", Long::class.java))
            .containsExactly(1L, 2L, 3L, 4L, 5L)
        assertThat(owner.queryForObject("""SELECT count(DISTINCT xmin::text) FROM progress_source_facts WHERE source_seq>=4""",
            Int::class.java)).isOne()
        fun at(instant: String) = AcceptedGoalHistory(JdbcUserStore(store.jdbc, store.transactions, mapper,
            Clock.fixed(Instant.parse(instant), ZoneOffset.UTC))).current(user)
        assertThat(at("2026-03-09T03:59:59Z").path("revision").asLong()).isZero()
        assertThat(at("2026-03-09T04:00:00Z").path("revision").asLong()).isOne()
        assertThat(AcceptedGoalHistory(store).page(user, null, 10).path("items").size()).isOne()
        assertThatThrownBy { store.jdbc.update("DELETE FROM accepted_goal_versions") }
            .isInstanceOf(org.springframework.dao.DataAccessException::class.java)
        events.handle("cookie.events.account.deletion.requested.v1", event(user, "account.deletion.requested"))
        goals.consume(GoalAttempts.SUBJECT, pending.envelope(encrypted))
        for (table in listOf("goal_attempts", "accepted_goal_versions", "progress_source_facts", "outbox_events")) {
            assertThat(owner.queryForObject("SELECT count(*) FROM $table", Int::class.java)).describedAs(table).isZero()
        }
    }

    @Test fun `retry waits for publication and isolates a failed transaction from the next attempt`() {
        val first = Pending()
        val second = Pending()
        val tm = object : DataSourceTransactionManager(store.jdbc.dataSource!!) {
            var fail = true
            override fun doBegin(transaction: Any, definition: org.springframework.transaction.TransactionDefinition) {
                if (fail) {
                    fail = false
                    throw org.springframework.transaction.CannotCreateTransactionException("synthetic outage")
                }
                super.doBegin(transaction, definition)
            }
        }
        val goals = attempts(JdbcUserStore(store.jdbc, TransactionTemplate(tm), mapper, clock))
        val failures = registry.counter("cookie.user.goal_attempt.retry_failures")
        val initial = failures.count()
        goals.retry()
        assertThat(failures.count()).isEqualTo(initial + 1)
        assertThat(owner.queryForList("SELECT user_id FROM outbox_events WHERE event_type=?", UUID::class.java, AssessmentWire.REQUEST))
            .containsExactly(second.user)
        goals.retry()
        assertThat(owner.queryForObject("SELECT count(*) FROM outbox_events WHERE user_id=? AND event_type=?", Int::class.java,
            first.user, AssessmentWire.REQUEST)).isOne()
    }

    @Test fun `broker outage keeps one unpublished command but lost results can be requested again`() {
        Pending()
        val goals = attempts()
        fun retry(): Int {
            owner.execute("UPDATE goal_attempts SET next_retry_at=now()")
            goals.retry()
            return owner.queryForObject("SELECT count(*) FROM outbox_events WHERE event_type=?", Int::class.java, AssessmentWire.REQUEST)!!
        }
        assertThat(retry()).isOne()
        assertThat(retry()).isOne()
        owner.execute("UPDATE outbox_events SET published_at=now()")
        assertThat(retry()).isEqualTo(2)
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
        val consumer = UserConsumer(mock(UserBroker::class.java), UserProperties(), events, attempts(), store, metrics)
        val message = mock(io.nats.client.Message::class.java)
        val metadata = mock(io.nats.client.impl.NatsJetStreamMetaData::class.java)
        `when`(message.subject).thenReturn(GoalAttempts.SUBJECT)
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
