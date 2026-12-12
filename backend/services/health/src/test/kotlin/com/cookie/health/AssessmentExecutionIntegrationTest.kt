package com.cookie.health

import com.cookie.contracts.assessment.AssessmentWire
import com.cookie.health.config.HealthProperties
import com.cookie.health.domain.AssessmentPolicy
import com.cookie.health.generated.model.HealthAssessmentInput
import com.cookie.health.messaging.HealthAssessmentExecution
import com.cookie.health.messaging.InvalidHealthEvent
import com.cookie.health.persistence.HealthDatabase
import com.cookie.health.persistence.HealthMeasurements
import com.cookie.health.security.AssessmentReceipts
import com.cookie.health.security.IdentityTokens
import com.cookie.health.transport.AssessmentController
import com.cookie.health.persistence.HealthImports
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.springframework.mock.web.MockHttpServletRequest
import java.util.Date
import com.cookie.health.transport.calculateAssessment
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.mock.env.MockEnvironment
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

@Tag("integration")
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AssessmentExecutionIntegrationTest {
    private val mapper = JsonMapper.builder().findAndAddModules().build()
    private val issued = Instant.parse("2026-11-18T12:00:00Z")
    private val oldHealth = RSAKeyGenerator(2048).keyID("old-health").generate()
    private val user = RSAKeyGenerator(2048).keyID("user").generate()
    private lateinit var signer: AssessmentReceipts
    private lateinit var execution: HealthAssessmentExecution
    private lateinit var jdbc: JdbcTemplate
    private lateinit var database: HealthDatabase

    @BeforeAll
    fun setup(@TempDir directory: Path) {
        val admin = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
        JdbcTemplate(admin).execute("CREATE ROLE health_app LOGIN PASSWORD 'runtime-test-only'")
        Flyway.configure().dataSource(admin).load().migrate()
        val runtime = DriverManagerDataSource(postgres.jdbcUrl, "health_app", "runtime-test-only")
        jdbc = JdbcTemplate(runtime)
        database = HealthDatabase(jdbc, TransactionTemplate(DataSourceTransactionManager(runtime)))
        // The broker delivers after expiry. The signed acceptance time, not delivery time, governs execution.
        val store = HealthMeasurements(database, mapper, Clock.fixed(issued.plusSeconds(3600), ZoneOffset.UTC))
        val old = ECKeyGenerator(Curve.P_256).keyID("old").generate()
        val current = ECKeyGenerator(Curve.P_256).keyID("current").generate()
        val health = RSAKeyGenerator(2048).keyID("health").generate()
        val env = MockEnvironment()
        fun file(name: String, data: String) = Files.writeString(directory.resolve(name), data).toString()
        val properties = HealthProperties().apply {
            receiptKeyPath = file("old.jwk", old.toJSONString())
            receiptVerificationKeys = file("verify.jwks", JWKSet(listOf(current.toPublicJWK(), old.toPublicJWK())).toString())
            assessmentDecryptionKeys = file("health.jwks", JWKSet(listOf(health, oldHealth)).toString(false))
            userEncryptionKeys = file("user.jwks", JWKSet(user.toPublicJWK()).toString())
        }
        signer = AssessmentReceipts(properties, env, mapper)
        properties.receiptKeyPath = file("current.jwk", current.toJSONString())
        execution = HealthAssessmentExecution(store, AssessmentReceipts(properties, env, mapper), properties, mapper, env)
    }

    @Test
    fun previewUsesExactClockAndExpiresAtLocalMidnight() {
        val now = Instant.parse("2026-11-18T20:45:00.250Z")
        val clock = Clock.fixed(now, ZoneOffset.UTC)
        val store = HealthMeasurements(database, mapper, clock)
        val identity = ECKeyGenerator(Curve.P_256).keyID("identity-test").keyUse(KeyUse.SIGNATURE)
            .algorithm(JWSAlgorithm.ES256).generate()
        val tokens = IdentityTokens({ JWKSet(identity.toPublicJWK()).toString() }, "issuer", "audience", clock)
        val account = UUID.fromString("019ac52e-ea44-71fb-8bbf-96726be82d44")
        val access = SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES256).keyID(identity.keyID).type(JOSEObjectType("at+jwt")).build(),
            JWTClaimsSet.Builder().subject(account.toString()).issuer("issuer").audience("audience")
                .jwtID("019ac52e-ea44-71fb-8bbf-96726be82d45").claim("sid", "019ac52e-ea44-71fb-8bbf-96726be82d46")
                .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(600))).build())
        access.sign(ECDSASigner(identity))
        val request = MockHttpServletRequest().apply { addHeader("Authorization", "Bearer ${access.serialize()}") }
        val controller = AssessmentController(database, tokens, signer, request, mapper, clock, store, HealthImports(store, clock))
        val model = mapper.treeToValue(input("2026-11-18T20:45:00.250Z"), HealthAssessmentInput::class.java)
            .copy(timezone = "Europe/Moscow")
        val preview = requireNotNull(controller.calculateNutritionAssessment(model).body)
        val midnight = Instant.parse("2026-11-18T21:00:00Z")
        assertThat(preview.expiresAt?.toInstant()).isEqualTo(midnight)
        assertThatThrownBy { AssessmentWire.claims(requireNotNull(preview.receipt), listOf(signer.publicKey), account, midnight) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(weights(account)).isEmpty()
        assertThat(results(account)).isEmpty()
        assertThatThrownBy { controller.calculateNutritionAssessment(model.copy(measuredAt = model.measuredAt.plusNanos(1000))) }
            .hasMessage("INVALID_ASSESSMENT")
    }

    @Test
    fun signedInitialWithUnrepresentableLocalDateCompletesWithoutWritingWeight() {
        val account = UUID.randomUUID()
        val command = command(account, "0001-01-01T00:00:00Z")
        handle(command)
        val result = AssessmentWire.decrypt(listOf(user), requireNotNull(results(account).single()), mapper)
        assertThat(result.path("outcome").asString()).isEqualTo("NEEDS_NEW_PREVIEW")
        assertThat(result.path("assessment").isNull).isTrue()
        assertThat(result.path("initialWeightId").isNull).isTrue()
        assertThat(weights(account)).isEmpty()
    }

    @Test
    fun retainedKeysAllowDelayedAcceptanceAndRetriesReuseOneExecution() {
        val account = UUID.randomUUID()
        val command = command(account)
        handle(command)
        handle(command)
        assertThat(jdbc.queryForList("SELECT causation_id FROM outbox_events WHERE user_id=?", UUID::class.java, account))
            .containsExactly(UUID.fromString(command.path("event_id").asString()), UUID.fromString(command.path("event_id").asString()))
        val encrypted = requireNotNull(results(account).single())
        val result = AssessmentWire.decrypt(listOf(user), encrypted, mapper)
        assertThat(result.path("outcome").asString()).isEqualTo("CALCULATED")
        assertThat(result.path("assessment").path("calories").path("center").asInt()).isEqualTo(2520)
        // User retries the same attempt as a new event after losing the first response.
        handle(command.put("event_id", UUID.randomUUID().toString()).put("aggregate_version", 2L))
        assertThat(results(account)).containsExactly(encrypted, encrypted)
        assertThat(weights(account)).containsExactly(UUID.fromString(result.path("initialWeightId").asString()))
        assertThat(jdbc.queryForObject("SELECT count(*) FROM assessment_executions WHERE user_id=?", Int::class.java, account))
            .isEqualTo(1)
    }

    @Test
    fun missingAggregateVersionRejectsCommandBeforeExecution() {
        val account = UUID.randomUUID()
        val command = command(account)
        command.remove("aggregate_version")
        assertThatThrownBy { handle(command) }.isInstanceOf(InvalidHealthEvent::class.java)
        assertThat(results(account)).isEmpty()
        assertThat(weights(account)).isEmpty()
        handle(command.put("aggregate_version", 1L))
        assertThat(results(account)).hasSize(1)
    }

    private fun input(measuredAt: String) = mapper.readTree(
            """{"purpose":"INITIAL","profileVersion":1,"goalRevision":0,"timezone":"UTC","sex":"MALE",
                "birthDate":"1996-01-01","heightCm":170,"currentWeightKg":70,"weeklyChangeKg":0,
                "activity":"INACTIVE","macroProfile":"BALANCED","standardAdultPolicyApplies":true,
                "measuredAt":"$measuredAt","measurementOffsetMinutes":-60,
                "foodRestrictions":[],"dietStyles":[],"allergies":[]}""",
        )
    private fun command(account: UUID, measuredAt: String = "2026-11-18T10:00:00Z"): ObjectNode {
        val attempt = UUID.randomUUID()
        val input = input(measuredAt)
        val date = issued.atZone(ZoneOffset.UTC).toLocalDate()
        val preview = calculateAssessment(mapper.treeToValue(input, HealthAssessmentInput::class.java), date)
        val receipt = signer.issue(account, input, mapper.valueToTree(preview), AssessmentPolicy.VERSION,
            date, issued, issued.plusSeconds(1800))
        val accepted = issued.plusSeconds(1799)
        val body = mapper.valueToTree<JsonNode>(mapOf(
            "accountId" to account, "attemptId" to attempt, "acceptedAt" to accepted.toString(),
            "receipt" to receipt, "calculation" to AssessmentWire.calculationInput(input),
        ))
        return mapper.valueToTree(mapOf(
            "event_id" to UUID.randomUUID(), "event_type" to AssessmentWire.REQUEST, "event_version" to 1,
            "occurred_at" to accepted.toString(), "producer" to "user", "aggregate_type" to "user",
            "aggregate_id" to account, "aggregate_version" to 1,
            "payload" to mapOf("accountId" to account, "attemptId" to attempt,
                "encryptedPayload" to AssessmentWire.encrypt(oldHealth.toPublicJWK(), body)),
        ))
    }

    private fun handle(event: ObjectNode) =
        execution.handle(HealthAssessmentExecution.SUBJECT, mapper.writeValueAsBytes(event))

    private fun results(account: UUID) = jdbc.queryForList(
        "SELECT payload->>'encryptedPayload' FROM outbox_events WHERE user_id=? AND event_type=?",
        String::class.java, account, AssessmentWire.RESULT,
    )

    private fun weights(account: UUID) =
        jdbc.queryForList("SELECT id FROM weight_measurements WHERE user_id=?", UUID::class.java, account)

    companion object {
        @Container @JvmStatic val postgres = PostgreSQLContainer("postgres:18.6-alpine3.24")
    }
}
