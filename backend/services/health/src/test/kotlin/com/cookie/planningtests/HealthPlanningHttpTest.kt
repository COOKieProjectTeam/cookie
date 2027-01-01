package com.cookie.planningtests

import com.cookie.health.client.HealthPlanningClient
import com.cookie.health.client.generated.model.GoalWindow
import com.cookie.health.client.generated.model.ScheduledGoalWindow
import com.cookie.health.config.HealthProperties
import com.cookie.health.internalapi.HealthPlanningController
import com.cookie.health.persistence.HealthGoals
import com.cookie.health.persistence.HealthDatabase
import com.cookie.health.persistence.HealthMeasurements
import com.cookie.health.persistence.HealthProfiles
import com.cookie.health.security.AssessmentReceipts
import com.cookie.health.generated.model.HealthAssessmentInput
import com.cookie.health.generated.model.HealthGoalAcceptance
import com.cookie.user.client.generated.model.HealthProfile
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Tag
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.mock.env.MockEnvironment
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.postgresql.PostgreSQLContainer
import com.cookie.health.security.IdentityTokens
import com.cookie.health.transport.HealthErrors
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Import
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Date
import java.util.UUID

/** Real generated client and server with real JWTs. Only the post-authorization storage read is stubbed. */
class HealthPlanningHttpTest {
    @EnableAutoConfiguration(exclude = [DataSourceAutoConfiguration::class])
    @Import(HealthPlanningController::class, HealthErrors::class)
    class Host

    private val now = Instant.parse("2026-12-01T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val account = UUID.fromString("019a0000-0000-7000-8000-000000000033")
    private val start = LocalDate.of(2026, 12, 2)
    private val end = start.plusDays(6)
    private val job = UUID.randomUUID()
    private val cycle = UUID.randomUUID()
    private fun key(id: String) = ECKeyGenerator(Curve.P_256).keyID(id)
        .keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.ES256).generate()
    private val worker = key("worker")
    private val grantKey = key("grant")
    private val identity = key("identity")
    private val mapper = JsonMapper.builder().findAndAddModules().build()

    private fun token(key: ECKey, type: String, source: String, target: String, subject: String,
                      seconds: Long, extra: Map<String, Any> = emptyMap()): String {
        val claims = JWTClaimsSet.Builder().subject(subject).issuer(source).audience(target)
            .jwtID(account.toString()).issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(seconds)))
        extra.forEach { (name, value) -> claims.claim(name, value) }
        return SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES256).keyID(key.keyID).type(JOSEObjectType(type)).build(),
            claims.build()).apply { sign(ECDSASigner(key)) }.serialize()
    }

    private fun withServer(dir: Path, goals: HealthGoals, test: (URI, HealthProperties) -> Unit) {
        fun keys(key: ECKey) = JWKSet(key.toPublicJWK()).toString()
        val settings = HealthProperties().apply {
            workloadIssuer = "https://workloads.test"
            workloadJwksPath = Files.writeString(dir.resolve("workers"), keys(worker)).toString()
            planningIssuer = "https://planning.test"
            planningJwksPath = Files.writeString(dir.resolve("issuer"), keys(grantKey)).toString()
        }
        val tokens = IdentityTokens({ keys(identity) }, settings.issuer, settings.audience, clock).also { it.refresh() }
        SpringApplicationBuilder(Host::class.java)
            .initializers(ApplicationContextInitializer<ConfigurableApplicationContext> { ctx ->
                ctx.beanFactory.registerSingleton("settings", settings)
                ctx.beanFactory.registerSingleton("goals", goals)
                ctx.beanFactory.registerSingleton("identity", tokens)
                ctx.beanFactory.registerSingleton("clock", clock)
            }).run("--server.port=0", "--server.address=127.0.0.1", "--spring.config.name=planning-test").use { ctx ->
                val origin = URI.create("http://127.0.0.1:" + (ctx as WebServerApplicationContext).webServer!!.port)
                test(origin, settings)
            }
    }

    private fun workload(subject: String = "meal_planner", audience: String = "health") =
        token(worker, "workload+jwt", "https://workloads.test", audience, subject, 120)
    private fun access(settings: HealthProperties) = token(identity, "at+jwt", settings.issuer, settings.audience,
        account.toString(), 60, mapOf("sid" to account.toString()))

    @Test fun onlyPlannerCanReadTheDelegatedWeekAndOnlyNutritionFields(@TempDir dir: Path) {
        val goals = Mockito.mock(HealthGoals::class.java)
        val snapshot = mapOf<String, Any?>("revision" to 3L, "effectiveFrom" to start, "outcome" to "CALCULATED",
            "calories" to mapOf("kind" to "POINT", "center" to 2200), "targetWeightKg" to 70, "reason" to "private")
        Mockito.`when`(goals.planning(account, start, now.plusSeconds(60))).thenReturn(true to mapOf(start to snapshot))
        withServer(dir, goals) { origin, settings ->
            val access = access(settings)
            val grant = token(grantKey, "planning-grant+jwt", settings.planningIssuer, "health", account.toString(), 60,
                mapOf("scope" to listOf("health.planning.scheduled"), "azp" to "meal_planner", "grantRevision" to 1,
                    "grantId" to UUID.randomUUID().toString(), "subscriptionPeriodId" to UUID.randomUUID().toString(),
                    "jobId" to job.toString(), "cycleId" to cycle.toString(), "weekStart" to start.toString(), "weekEnd" to end.toString()))
            val planner = HealthPlanningClient(origin, true)
            val window = GoalWindow(account, start, end)
            val scheduled = ScheduledGoalWindow(account, job, cycle, start, end)
            val delegated = planner.call(workload()) { it.getHealthPlanningGoals(access, window, null) }
            val background = planner.call(workload()) { it.getScheduledHealthPlanningGoals(grant, scheduled, null) }
            check(delegated == background && delegated.accountId == account && delegated.days.size == 7)
            check(delegated.days.first().goal?.calories?.center?.toInt() == 2200)
            check(delegated.days.drop(1).all { it.goal == null })
            val http = HttpClient.newHttpClient()
            fun expect(status: Int, body: Any = window, bearer: String = workload(), both: Boolean = false) {
                val path = if (body is GoalWindow) "/internal/v1/planning/goals" else "/internal/v1/planning-jobs/goals"
                val request = HttpRequest.newBuilder(origin.resolve(path)).header("Authorization", "Bearer $bearer")
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body)))
                if (body is GoalWindow || both) request.header("X-Cookie-User-Token", access)
                if (body is ScheduledGoalWindow || both) request.header("X-Cookie-Planning-Grant", grant)
                val response = http.send(request.build(), HttpResponse.BodyHandlers.ofString())
                check(response.statusCode() == status)
                check("targetWeightKg" !in response.body() && "private" !in response.body())
                check(response.headers().firstValue("Cache-Control").orElse("") == "no-store")
            }
            expect(200)
            expect(403, window.copy(accountId = UUID.randomUUID()))
            expect(400, window.copy(weekEnd = end.plusDays(1)))
            expect(403, bearer = workload("recipe"))
            expect(401, bearer = workload(audience = "user"))
            expect(403, both = true)
            expect(403, scheduled.copy(jobId = UUID.randomUUID()))
            expect(403, scheduled.copy(weekStart = start.plusDays(1), weekEnd = end.plusDays(1)))
            expect(403, scheduled, both = true)
            Mockito.verify(goals, Mockito.times(3)).planning(account, start, now.plusSeconds(60))
            Mockito.verifyNoMoreInteractions(goals)
        }
    }

    @Test @Tag("integration")
    fun acceptedDatesAndWeightPauseReachGeneratedPlannerClient(@TempDir dir: Path) {
        PostgreSQLContainer("postgres:18.6-alpine3.24").use { pg ->
            pg.start()
            val admin = DriverManagerDataSource(pg.jdbcUrl, pg.username, pg.password)
            JdbcTemplate(admin).execute("CREATE ROLE health_app LOGIN PASSWORD 'test-only-runtime'")
            Flyway.configure().dataSource(admin).load().migrate()
            val runtime = DriverManagerDataSource(pg.jdbcUrl, "health_app", "test-only-runtime")
            val db = HealthDatabase(JdbcTemplate(runtime), TransactionTemplate(DataSourceTransactionManager(runtime)))
            val measurements = HealthMeasurements(db, mapper, clock)
            val env = MockEnvironment().apply { setActiveProfiles("test") }
            val profile = HealthProfile(account, 1, "UTC", false, emptyList(), emptyList(),
                "MALE", LocalDate.of(1996, 8, 1), 180.0, "INACTIVE", start.minusDays(1), start)
            val goals = HealthGoals(measurements, HealthProfiles { user, _ -> check(user == account); profile },
                AssessmentReceipts(HealthProperties(), env, mapper), clock)
            withServer(dir, goals) { origin, settings ->
                val client = HealthPlanningClient(origin, true)
                fun week() = client.call(workload()) {
                    it.getHealthPlanningGoals(access(settings), GoalWindow(account, start.minusDays(1), end.minusDays(1)), null)
                }
                check(!week().hasAcceptedGoal)
                fun accept(input: HealthAssessmentInput) {
                    val preview = goals.preview(account, input)
                    val command = HealthGoalAcceptance(input, requireNotNull(preview.receipt), false)
                    goals.accept(account, UUID.randomUUID(), command)
                }
                accept(HealthAssessmentInput(HealthAssessmentInput.Purpose.INITIAL, 1, 0,
                    0.toBigDecimal(), false, 85.toBigDecimal(), now.minusSeconds(100).atOffset(ZoneOffset.UTC), 0))
                check(week().days.all { it.goal?.revision == 1L })
                accept(HealthAssessmentInput(HealthAssessmentInput.Purpose.RECALC, 1, 1,
                    "-0.25".toBigDecimal(), false, targetWeightKg = 75.toBigDecimal()))
                val revised = week()
                check(revised.days.first().goal?.revision == 1L)
                check(revised.days.drop(1).all { it.goal?.revision == 2L })
                check(revised.days[1].goal?.calories?.center != revised.days[0].goal?.calories?.center)
                measurements.addManual(account, UUID.randomUUID(), 8.toBigDecimal(), now.atOffset(ZoneOffset.UTC), 0)
                check(week().days.all { it.goal == null })
                check(week().hasAcceptedGoal)
                check(db.jdbc.queryForObject("SELECT count(*) FROM goal_versions WHERE user_id=?", Int::class.java, account) == 3)
            }
        }
    }
}
