package com.cookie.user

import com.cookie.contracts.assessment.AssessmentWire
import com.cookie.user.persistence.GoalAcceptanceService
import com.cookie.user.persistence.JdbcUserStore
import com.cookie.user.security.IdentityTokens
import com.cookie.user.transport.SystemController
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import org.assertj.core.api.Assertions.*
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.util.UUID

@Tag("integration")
@Testcontainers
class GoalAcceptanceMigrationIntegrationTest {
    @Test fun `v8 cutover refuses outstanding work and preserves history and final command results`() {
        val source = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
        val owner = JdbcTemplate(source)
        owner.execute("CREATE ROLE user_app LOGIN PASSWORD 'runtime-test-only'")
        Flyway.configure().dataSource(source).target("8").load().migrate()
        val runtime = DriverManagerDataSource(postgres.jdbcUrl, "user_app", "runtime-test-only")
        val publicKey = ECKeyGenerator(Curve.P_256).keyID("test").algorithm(JWSAlgorithm.ES256)
            .keyUse(KeyUse.SIGNATURE).generate().toPublicJWK()
        val tokens = IdentityTokens({ JWKSet(publicKey).toString() }, "https://test.invalid", "test", Clock.systemUTC())
        tokens.refresh()
        assertThat(tokens.ready()).isTrue()
        val probes = SystemController(runtime, tokens)
        assertThat(probes.getReadiness().statusCode.value()).isEqualTo(503)
        val mapper = JsonMapper.builder().findAndAddModules().build()
        val store = JdbcUserStore(JdbcTemplate(runtime), TransactionTemplate(DataSourceTransactionManager(runtime)), mapper, Clock.systemUTC())
        val account = store.newId()
        val receipt = UUID.randomUUID()
        val key = UUID.randomUUID()
        val attempt = store.newId()
        val input = mapper.createObjectNode()
        fun record(id: UUID, commandKey: UUID, nonce: UUID) {
            store.command(account, commandKey, "assessment:INITIAL", listOf("preview", AssessmentWire.hash(mapper, input)), JsonNode::class.java) {
                store.jdbc.update("""INSERT INTO goal_attempts(id,user_id,purpose,receipt_id,intent_hash,result_hash,
                    accepted_at,effective_from,encrypted_input,encrypted_command)
                    VALUES (?,?,'INITIAL',?,'test','test',now(),CURRENT_DATE,'old-input','old-command')""", id, account, nonce)
                mapper.readTree("""{"onboardingId":"$id","status":"PENDING","statusUrl":"/v1/me/goal-attempts/$id"}""")
            }
        }
        val incompatible = store.newId()
        val priorKey = UUID.randomUUID()
        record(incompatible, priorKey, UUID.randomUUID())
        owner.update("""UPDATE goal_attempts SET status='NEEDS_NEW_PREVIEW',encrypted_command=NULL,encrypted_input=NULL,
            response='{"status":"NEEDS_NEW_PREVIEW"}'::jsonb WHERE id=?""", incompatible)
        record(attempt, key, receipt)
        fun migrate() = Flyway.configure().dataSource(source).load().migrate()
        assertThatThrownBy { migrate() }.hasStackTraceContaining("Drain pending assessments")
        val goalId = store.newId()
        owner.update("""UPDATE goal_attempts SET status='COMPLETED',encrypted_command=NULL,encrypted_input=NULL,
            response='{"status":"COMPLETED","outcome":"NO_CALORIE_GOAL","reason":"OUTSIDE_POLICY_SCOPE",
                "goalRevision":1,"hydrationRevision":1}'::jsonb WHERE id=?""", attempt)
        owner.update("""INSERT INTO accepted_goal_versions(id,user_id,attempt_id,revision,effective_from,accepted_at,policy_version,
            outcome,reason,goal) VALUES (?,?,?,1,CURRENT_DATE,now(),'test','NO_CALORIE_GOAL','OUTSIDE_POLICY_SCOPE',
            '{"id":"$goalId","revision":1,"outcome":"NO_CALORIE_GOAL","reason":"OUTSIDE_POLICY_SCOPE"}'::jsonb)""",
            goalId, account, attempt)
        owner.update("""INSERT INTO outbox_events(event_id,user_id,event_type,aggregate_version,payload)
            VALUES (?,?,'user.goal_assessment.requested',3,'{}'::jsonb)""", store.newId(), account)
        assertThatThrownBy { migrate() }.hasStackTraceContaining("Drain pending assessments")
        owner.update("UPDATE outbox_events SET published_at=now() WHERE event_type='user.goal_assessment.requested'")
        Flyway.configure().dataSource(source).target("9").load().migrate()
        assertThat(probes.getReadiness().statusCode.value()).isEqualTo(503)
        owner.update("""INSERT INTO outbox_events(event_id,user_id,event_type,aggregate_version,payload)
            VALUES (?,?,'user.initial_weight.requested',4,'{}'::jsonb)""", store.newId(), account)
        assertThatThrownBy { migrate() }.hasStackTraceContaining("Drain unpublished initial weight")
        owner.update("UPDATE outbox_events SET published_at=now() WHERE event_type='user.initial_weight.requested'")
        migrate()
        owner.execute("SELECT user_apply_runtime_grants()")
        assertThat(probes.getReadiness().statusCode.value()).isEqualTo(200)
        assertThat(owner.queryForObject("SELECT to_regclass('goal_attempts') IS NULL", Boolean::class.java)).isTrue()
        assertThat(store.jdbc.queryForObject("SELECT receipt_id FROM accepted_goal_versions WHERE user_id=? AND id=?",
            UUID::class.java, account, goalId)).isEqualTo(receipt)
        assertThatThrownBy { store.jdbc.update("UPDATE accepted_goal_versions SET receipt_id=gen_random_uuid()") }
            .isInstanceOf(org.springframework.dao.DataAccessException::class.java)
        val archived = com.cookie.user.persistence.AcceptedGoalHistory(store).frozenPage(account, 0)
        val snapshot = mapper.readTree((archived["legacyGoals"] as List<*>).single().toString())
        assertThat(snapshot.path("effectiveFrom").isString).isTrue()
        assertThat(snapshot.path("policyVersion").asString()).isEqualTo("test")
        val service = GoalAcceptanceService(store)
        val replay = service.accept(account, key, "INITIAL", "preview", input)
        assertThat(replay.properties().map { it.key }).containsExactlyInAnyOrder(
            "onboardingCompleted", "outcome", "reason", "goalRevision", "hydrationRevision")
        assertThat(replay.path("onboardingCompleted").asBoolean()).isTrue()
        assertThat(replay.path("goalRevision").longValue()).isOne()
        assertThatThrownBy { service.accept(account, priorKey, "INITIAL", "preview", input) }.hasMessage("NEEDS_NEW_PREVIEW")
        assertThat(owner.queryForObject("SELECT count(*) FROM outbox_events WHERE event_type=?",
            Int::class.java, AssessmentWire.INITIAL_WEIGHT)).isOne()
    }

    companion object { @Container @JvmStatic val postgres = PostgreSQLContainer("postgres:18-alpine") }
}
