package com.cookie.health

import com.cookie.health.config.HealthProperties
import com.cookie.health.domain.AssessmentPolicy
import com.cookie.health.generated.model.HealthAssessmentInput
import com.cookie.health.security.AssessmentReceipts
import com.cookie.health.transport.calculateAssessment
import com.cookie.mobile.generated.api.HealthApi
import com.cookie.mobile.generated.model.HealthBatch
import com.cookie.mobile.generated.model.HealthBatchResult
import com.cookie.mobile.generated.model.HealthConnectionInput
import com.cookie.mobile.generated.model.HealthImportItem
import com.cookie.platform.messaging.DevelopmentJetStreamTopology
import io.nats.client.api.ConsumerConfiguration
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import org.testcontainers.containers.GenericContainer
import org.testcontainers.images.builder.Transferable
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.json.JsonMapper
import java.net.ServerSocket
import java.net.URI
import java.net.URLDecoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.sql.DriverManager
import java.time.Duration
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

import io.nats.client.Nats
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/** Runs actual Identity and domain JARs with PostgreSQL, JetStream and SMTP. */
@Tag("integration")
@Testcontainers
class GoalAcceptanceIntegrationTest {
    @Test
    fun rejectUnstorablePreviewAndCoercedInputsWithoutEchoingHealthData() {
        val token = createAccount()
        val candidate = input(token, "INITIAL", 0, true)
        val invalidDate = candidate + mapOf("measuredAt" to "0001-01-01T00:00:00Z", "measurementOffsetMinutes" to -60)
        val connectionId = mapper.readTree(postConnection(token).body()).path("connectionId").asString()
        fun invalid(path: String, data: String, method: String = "POST"): Int {
            val response = request(healthPort, method, "/v1/health/$path", data, token, keyed(UUID.randomUUID()))
            if (response.statusCode() == 400) {
                assertThat(response.body()).doesNotContain("62.38", "VEGAN", "receipt", "0001-01")
                assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store")
            }
            return response.statusCode()
        }
        val date = candidate.getValue("measuredAt")
        val item = """{"op":"WEIGHT_UPSERT","externalId":"scale","valueKg":62.380000000000001,
            "measuredAt":"$date","measurementOffsetMinutes":0}"""
        val statuses = listOf(
            invalid("nutrition-assessments", mapper.writeValueAsString(invalidDate)),
            invalid("weight", """{"valueKg":"62.38","measuredAt":"$date","measurementOffsetMinutes":0}"""),
            invalid("connections/$connectionId/batches", """{"generation":1,"seq":1,"items":[$item]}"""),
            invalid("activity/primary-connection", """{"connectionId":"$connectionId","revision":1.9}""", "PUT"),
        )
        assertThat(statuses).containsExactly(400, 400, 400, 400)
        assertThat(mapper.readTree(get(healthPort, "/v1/health/weight", token).body()).path("items").size()).isZero()
    }

    private fun postConnection(token: String) = request(healthPort, "POST", "/v1/health/connections",
        """{"platform":"HEALTH_CONNECT","timezone":"UTC"}""", token, keyed(UUID.randomUUID()))

    @Test
    fun batchCountAndByteLimitsAreInclusive() {
        val token = createAccount()
        val connection = mapper.readTree(postConnection(token).body())
        val path = "/v1/health/connections/${connection.path("connectionId").asString()}/batches"
        val item = """{"op":"ACTIVITY_SNAPSHOT","localDate":"${connection.path("initialTo").asString()}","timezone":"UTC","steps":0}"""
        fun batch(size: Int) = """{"generation":1,"seq":1,"items":[${List(size) { item }.joinToString(",")}]}"""
        fun send(data: String) = request(healthPort, "POST", path, data, token, keyed(UUID.randomUUID()))
        assertThat(send(batch(0)).statusCode()).isEqualTo(400)
        assertThat(send(batch(101)).statusCode()).isEqualTo(400)
        val exact = batch(100).padEnd(256 * 1024)
        assertThat(send("$exact ").statusCode()).isEqualTo(413)
        val response = send(exact)
        assertThat(response.statusCode()).isEqualTo(200)
        assertThat(mapper.readTree(response.body()).path("items").size()).isEqualTo(100)
    }

    @Test
    fun generatedClientImportsUnknownActivityMetrics() = runBlocking<Unit> {
        val token = createAccount()
        val port = gateway.getMappedPort(8085)
        val engine = CIO.create()
        try {
            val client = HealthApi(baseUrl = "http://localhost:$port/v1", httpClientEngine = engine)
            client.setBearerToken(token)
            val connection = client.registerHealthConnection(UUID.randomUUID().toString(),
                HealthConnectionInput(HealthConnectionInput.Platform.HEALTH_CONNECT, "UTC")).body()
            val snapshot = HealthImportItem(HealthImportItem.Op.ACTIVITY_SNAPSHOT, localDate = connection.initialTo, timezone = "UTC")
            val items = listOf(snapshot.copy(steps = 42), snapshot.copy(activeKcal = 12.5), snapshot)
            for ((index, item) in items.withIndex()) {
                val batch = HealthBatch(connection.generation, index + 1L, listOf(item))
                val response = client.importHealthBatch(connection.connectionId, UUID.randomUUID().toString(), batch)
                assertThat(response.status).isEqualTo(200)
                assertThat(response.body().status).isEqualTo(HealthBatchResult.Status.COMMITTED)
            }
            val explicitNulls = """{"generation":${connection.generation},"seq":4,"items":[{"op":"ACTIVITY_SNAPSHOT",
                "localDate":"${connection.initialTo}","timezone":"UTC","steps":null,"activeKcal":null}]}"""
            val response = request(port, "POST", "/v1/health/connections/${connection.connectionId}/batches",
                explicitNulls, token, keyed(UUID.randomUUID()))
            assertThat(response.statusCode()).isEqualTo(200)
            assertThat(mapper.readTree(response.body()).path("items")[0].path("status").asString()).isEqualTo("UNCHANGED")

            DriverManager.getConnection(database("health"), postgres.username, postgres.password).use { db ->
                db.prepareStatement("SELECT payload FROM outbox_events WHERE connection_id=? ORDER BY aggregate_version").use { query ->
                    query.setObject(1, UUID.fromString(connection.connectionId))
                    query.executeQuery().use { rows ->
                        for (item in items) {
                            assertThat(rows.next()).isTrue()
                            val payload = mapper.readTree(rows.getString(1))
                            assertThat(payload.get("steps")).isEqualTo(mapper.valueToTree<JsonNode>(item.steps))
                            val kcal = payload.get("activeKcal")
                            if (item.activeKcal == null) assertThat(kcal.isNull).isTrue()
                            else assertThat(kcal.asDouble()).isEqualTo(item.activeKcal)
                        }
                        assertThat(rows.next()).isFalse()
                    }
                }
            }
        } finally {
            engine.close()
        }
    }

    @Test fun rejectsInitialWeightWhoseMeasurementDayPrecedesYearOne() {
        val token = createAccount()
        val body = input(token, "INITIAL", 0L, true) + mapOf(
            "measuredAt" to "0001-01-01T00:00:00Z", "measurementOffsetMinutes" to -60,
        )
        val rejected = post(gateway.getMappedPort(8085), "/v1/health/nutrition-assessments", body, token)
        assertThat(rejected.statusCode()).isEqualTo(400)
        assertThat(rejected.body()).contains("INVALID_ASSESSMENT").doesNotContain("receipt")

        // Simulate a preview issued by the previous Health release. User must still
        // reject it before enqueuing a command, even when the signature is valid.
        val props = HealthProperties().apply {
            receiptKeyPath = healthEnvironment.getValue("COOKIE_HEALTH_RECEIPT_KEY_PATH")
            receiptVerificationKeys = healthEnvironment.getValue("COOKIE_HEALTH_RECEIPT_VERIFICATION_KEYS")
        }
        val signer = AssessmentReceipts(props, MockEnvironment(), mapper)
        val account = UUID.fromString(com.nimbusds.jwt.SignedJWT.parse(token).jwtClaimsSet.subject)
        val now = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        val date = now.atZone(ZoneOffset.UTC).toLocalDate()
        val input = mapper.valueToTree<JsonNode>(body)
        val result = calculateAssessment(mapper.treeToValue(input, HealthAssessmentInput::class.java), date)
        val receipt = signer.issue(account, input, mapper.valueToTree(result), AssessmentPolicy.VERSION,
            date, now, minOf(now.plusSeconds(1800), date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()))
        val accepted = request(userPort, "POST", "/v1/me/onboarding",
            mapper.writeValueAsString(mapOf("receipt" to receipt, "input" to body)), token, keyed(UUID.randomUUID()))
        assertThat(accepted.statusCode()).isEqualTo(400)
        assertThat(accepted.body()).contains("INVALID_REQUEST")
        DriverManager.getConnection(database("user_service"), postgres.username, postgres.password).use { db ->
            db.prepareStatement("SELECT id FROM goal_attempts WHERE user_id=?").use { query ->
                query.setObject(1, account)
                query.executeQuery().use { assertThat(it.next()).isFalse() }
            }
        }
        assertThat(get(userPort, "/v1/me/profile", token).body()).contains("\"onboardingCompleted\":false")
    }

    @Test
    fun identityUserHealthRestartE2E() {
        assertThat(get(gateway.getMappedPort(8085),"/healthz").statusCode()).isEqualTo(404)
        assertThat(get(gateway.getMappedPort(8085),"/readyz").statusCode()).isEqualTo(404)
        val accountToken = createAccount()
        val otherToken = createAccount()
        val account = UUID.fromString(com.nimbusds.jwt.SignedJWT.parse(accountToken).jwtClaimsSet.subject)
        await().atMost(Duration.ofSeconds(15)).until {
            DriverManager.getConnection(database("health"), postgres.username, postgres.password).use { db ->
                db.prepareStatement("SELECT active_count FROM connection_summaries WHERE user_id=?").use { query ->
                    query.setObject(1, account)
                    query.executeQuery().use { rows -> rows.next() && rows.getInt(1) == 0 }
                }
            }
        }
        var input = input(accountToken, "INITIAL", 0L, false)
        for (stale in listOf(input + ("goalRevision" to 1L), input + ("profileVersion" to 42L))) {
            val receipt = preview(accountToken, stale).path("receipt").asString()
            val response = request(userPort, "POST", "/v1/me/onboarding",
                mapper.writeValueAsString(mapOf("receipt" to receipt, "input" to stale)), accountToken, keyed(UUID.randomUUID()))
            assertThat(response.statusCode()).isEqualTo(409)
            assertThat(response.body()).contains("NEEDS_NEW_PREVIEW")
        }
        assertThat(count("user_service","goal_attempts")).isZero()
        val healthPreview = preview(accountToken, input)
        assertThat(healthPreview.path("outcome").asString()).isEqualTo("NO_CALORIE_GOAL")
        assertThat(count("health","weight_measurements")).isZero()
        val receipt = healthPreview.path("receipt").asString()
        val acceptance = mapOf("receipt" to receipt, "input" to input)
        val key = UUID.randomUUID()
        val tampered = acceptance + ("input" to (input + ("measurementOffsetMinutes" to 0)))
        assertThat(request(userPort, "POST", "/v1/me/onboarding", mapper.writeValueAsString(tampered),
            accountToken, keyed(UUID.randomUUID())).statusCode()).isEqualTo(409)
        val wrongAccount = request(userPort, "POST", "/v1/me/onboarding", mapper.writeValueAsString(acceptance),
            otherToken, keyed(UUID.randomUUID()))
        assertThat(wrongAccount.statusCode()).isEqualTo(409)

        healthProcess.destroyForcibly()
        assertThat(healthProcess.waitFor(15,TimeUnit.SECONDS)).isTrue()
        processes.remove(healthProcess)
        val accepted = request(userPort, "POST", "/v1/me/onboarding", mapper.writeValueAsString(acceptance), accountToken,keyed(key))
        assertThat(accepted.statusCode()).withFailMessage(accepted.body()).isEqualTo(202)
        val statusUrl = accepted.headers().firstValue("Location").orElseThrow()
        assertThat(get(userPort,statusUrl,otherToken).statusCode()).isEqualTo(404)
        assertThat(get(userPort,statusUrl,accountToken).body()).contains("PENDING")
        val replay = request(userPort, "POST", "/v1/me/onboarding", mapper.writeValueAsString(acceptance), accountToken,keyed(key))
        assertThat(mapper.readTree(replay.body()).path("onboardingId")).isEqualTo(mapper.readTree(accepted.body()).path("onboardingId"))
        val secondKey = request(userPort, "POST", "/v1/me/onboarding", mapper.writeValueAsString(acceptance), accountToken,keyed(UUID.randomUUID()))
        assertThat(secondKey.statusCode()).isEqualTo(202)
        assertThat(secondKey.headers().firstValue("Location").orElseThrow()).isEqualTo(statusUrl)
        assertThat(count("user_service","goal_attempts")).isEqualTo(1)
        // Simulate loss of a result after the broker ACK is durable on both sides.
        // An unpublished command follows the publisher lease path instead.
        Nats.connect(brokerUrl("admin")).use { connection ->
            val manager = connection.jetStreamManagement()
            await().atMost(Duration.ofSeconds(15)).until {
                runCatching {
                    val message = manager.getLastMessage("COOKIE_EVENTS", "cookie.events.user.goal_assessment.requested.v1")
                    val id = UUID.fromString(mapper.readTree(message.data).path("event_id").asString())
                    DriverManager.getConnection(database("user_service"), postgres.username, postgres.password).use { db ->
                        db.prepareStatement("SELECT published_at IS NOT NULL FROM outbox_events WHERE event_id=?").use { query ->
                            query.setObject(1, id)
                            query.executeQuery().use { rows -> rows.next() && rows.getBoolean(1) }
                        }
                    }
                }.getOrDefault(false)
            }
        }
        userProcess.destroyForcibly()
        assertThat(userProcess.waitFor(15,TimeUnit.SECONDS)).isTrue()
        processes.remove(userProcess)
        healthProcess = start("health",healthEnvironment)
        awaitService(healthPort)
        // Simulate the result leaving broker retention while User is down.
        Nats.connect(brokerUrl("admin")).use { connection ->
            val manager = connection.jetStreamManagement()
            val subject = "cookie.events.health.goal_assessment.resolved.v1"
            await().atMost(Duration.ofSeconds(25)).until {
                runCatching { manager.getLastMessage("COOKIE_EVENTS", subject).seq > 0 }.getOrDefault(false)
            }
            val message = manager.getLastMessage("COOKIE_EVENTS", subject)
            manager.deleteMessage("COOKIE_EVENTS", message.seq)
        }
        assertThat(count("health","assessment_executions")).isEqualTo(1)
        DriverManager.getConnection(database("user_service"),postgres.username,postgres.password).use { connection ->
            connection.createStatement().use { it.executeUpdate("UPDATE goal_attempts SET next_retry_at=now() WHERE status='PENDING'") }
        }
        userProcess = start("user", userEnvironment)
        awaitService(userPort)
        val completed = awaitAttempt(statusUrl,accountToken)
        assertThat(completed.path("outcome").asString()).isEqualTo("NO_CALORIE_GOAL")
        assertThat(count("health","weight_measurements")).isEqualTo(1)
        val measurement = mapper.readTree(get(healthPort, "/v1/health/weight", accountToken).body()).path("items")[0]
        val localDate = Instant.parse(input.getValue("measuredAt").toString()).atOffset(java.time.ZoneOffset.ofHours(3)).toLocalDate()
        assertThat(measurement.path("measurementLocalDate").stringValue()).isEqualTo(localDate.toString())
        assertThat(count("user_service","accepted_goal_versions")).isEqualTo(1)
        assertThat(count("user_service","hydration_goal_versions")).isEqualTo(1)

        val water = request(userPort, "PUT", "/v1/me/goals/hydration", """{"targetMl":2100}""",accountToken,keyed(UUID.randomUUID()))
        assertThat(water.statusCode()).withFailMessage(water.body()).isEqualTo(200)
        input = input(accountToken, "RECALC", 1L, true)
        val recalculated = preview(accountToken,input)
        val recalc = request(userPort,"POST","/v1/me/goals/acceptances",mapper.writeValueAsString(mapOf(
            "input" to input,"receipt" to recalculated.path("receipt").asString())),accountToken,keyed(UUID.randomUUID()))
        assertThat(recalc.statusCode()).withFailMessage(recalc.body()).isEqualTo(202)
        val recalcStatus = awaitAttempt(recalc.headers().firstValue("Location").orElseThrow(),accountToken)
        assertThat(recalcStatus.path("outcome").asString()).isEqualTo("CALCULATED")
        assertThat(count("health","weight_measurements")).isEqualTo(1)
        assertThat(count("user_service","accepted_goal_versions")).isEqualTo(2)
        val current = mapper.readTree(get(userPort, "/v1/me/goals/current", accountToken).body())
        assertThat(current.path("revision").asLong()).isEqualTo(2)
        assertThat(current.path("latestRevision").asLong()).isEqualTo(2)
        val history = "/v1/me/goals/history?limit=1"
        val page = mapper.readTree(get(userPort, history, accountToken).body())
        assertThat(page.path("items").single().path("id")).isEqualTo(current.path("id"))
        val previous = mapper.readTree(get(userPort, history + "&cursor=" + page.path("nextCursor").asString(), accountToken).body())
        assertThat(previous.path("items").single().path("revision").asLong()).isOne()
        assertThat(previous.path("items").single().path("outcome").asString()).isEqualTo("NO_CALORIE_GOAL")
        assertThat(count("user_service","hydration_goal_versions")).isEqualTo(2)
        assertThat(mapper.readTree(get(userPort,"/v1/me/goals/hydration",accountToken).body()).path("targetMl").asInt()).isEqualTo(2100)

        val deletion = request(identityPort,"POST","/v1/auth/account-deletion-requests",
            mapper.writeValueAsString(mapOf("currentPassword" to PASSWORD)),accountToken,keyed(UUID.randomUUID()))
        assertThat(deletion.statusCode()).isEqualTo(202)
        await().atMost(Duration.ofSeconds(20)).until { get(healthPort,"/v1/health/weight",accountToken).statusCode()==404 }
        assertThat(count("health","weight_measurements")).isZero()
        await().atMost(Duration.ofSeconds(20)).until { count("user_service","accepted_goal_versions")==0 }
        assertThat(get(healthPort,"/v1/health/weight",otherToken).statusCode()).isEqualTo(200)
    }

    private fun createAccount(): String {
        val attempt = UUID.randomUUID()
        val email = "health-${attempt.toString().take(8)}@example.ru"
        val proof = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
        val registration = post(identityPort,"/v1/auth/email/register",mapOf(
            "registrationAttemptId" to attempt,"email" to email,"password" to PASSWORD,"registrationProof" to proof,"locale" to "en"))
        assertThat(registration.statusCode()).isEqualTo(202)
        fun inbox() = mapper.readTree(get(mailpit.getMappedPort(8025),"/api/v1/messages").body()).path("messages")
        fun message() = inbox().firstOrNull { m -> m.path("To").any { it.path("Address").asString() == email } }
        await().atMost(Duration.ofSeconds(40)).until { message()!=null }
        val id = requireNotNull(message()).path("ID").asString()
        val text = mapper.readTree(get(mailpit.getMappedPort(8025),"/api/v1/message/$id").body()).path("Text").asString()
        val token = URLDecoder.decode(text.lineSequence().first { it.contains("#token=") }.substringAfter("#token="),StandardCharsets.UTF_8)
        assertThat(post(identityPort,"/v1/auth/email/verification/confirm",mapOf("token" to token,"registrationProof" to proof)).statusCode()).isEqualTo(204)
        val login = post(identityPort,"/v1/auth/email/login",mapOf("email" to email,"password" to PASSWORD,"deviceId" to "health-e2e"))
        assertThat(login.statusCode()).isEqualTo(200)
        return mapper.readTree(login.body()).path("accessToken").asString()
    }

    private fun input(token: String, purpose: String, revision: Long, standard: Boolean): Map<String,Any> {
        val profile = mapper.readTree(get(userPort,"/v1/me/profile",token).body())
        return mapOf("purpose" to purpose,"timezone" to "UTC","profileVersion" to profile.path("version").asLong(),
            "goalRevision" to revision,"sex" to "MALE","birthDate" to "1996-01-01","heightCm" to 170,"currentWeightKg" to 70,
            "weeklyChangeKg" to 0,"activity" to "ACTIVE","macroProfile" to "BALANCED","standardAdultPolicyApplies" to standard,
            "measuredAt" to Instant.now().minusSeconds(1).truncatedTo(ChronoUnit.MICROS).toString(),
            "measurementOffsetMinutes" to 180,
            "foodRestrictions" to listOf("VEGAN"),"dietStyles" to emptyList<String>(),"allergies" to emptyList<String>())
    }

    private fun preview(token: String, input: Map<String,Any>): JsonNode {
        val response = post(gateway.getMappedPort(8085),"/v1/health/nutrition-assessments",input,token)
        assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(200)
        return mapper.readTree(response.body())
    }

    private fun awaitAttempt(url: String, token: String): JsonNode {
        fun current() = mapper.readTree(get(userPort,url,token).body())
        await().atMost(Duration.ofSeconds(35)).until { current().path("status").asString()=="COMPLETED" }
        return current()
    }

    private fun keyed(key: UUID) = mapOf("Idempotency-Key" to key.toString())

    private fun count(database: String, table: String): Int =
        DriverManager.getConnection(Companion.database(database),postgres.username,postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT count(*) FROM $table").use { rows -> check(rows.next()); rows.getInt(1) }
            }
        }

    companion object {
        private const val PASSWORD = "Integration-Strong-Password-2026"
        class ServiceContainer(image: String) : GenericContainer<ServiceContainer>(image)
        @Container @JvmStatic val postgres = PostgreSQLContainer("postgres:18.6-alpine3.24").withDatabaseName("identity")
        private fun operatorConfig(name: String): String =
            Files.readString(Path.of(requireNotNull(System.getProperty("cookie.test.broker-config")), name))

        private val brokerConfig = """
            jetstream {}
            no_auth_user: identity
            authorization {
              users: [
                {user: identity, permissions: {
                  publish: ["cookie.events.account.activated.v1", "cookie.events.account.deletion.requested.v1",
                    "cookie.events.notification.email.requested.v1", "${'$'}JS.API.STREAM.INFO.COOKIE_EVENTS"],
                  subscribe: ["_INBOX.cookie.identity.>"]
                }},
                {user: admin, password: fixture-only},
                $healthBrokerUser,
                {user: user, password: fixture-only, permissions: ${operatorConfig("user-nats-permissions.json")}}
              ]
            }
        """.trimIndent()
        @Container @JvmStatic val nats = ServiceContainer("nats:2.14.6-alpine3.22").withExposedPorts(4222)
            .withCopyToContainer(Transferable.of(brokerConfig), "/etc/nats/test.conf").withCommand("-c", "/etc/nats/test.conf")
        @Container @JvmStatic val redis = ServiceContainer("redis:8.2-alpine").withExposedPorts(6379)
        @Container @JvmStatic val mailpit = ServiceContainer("axllent/mailpit:v1.31.0").withExposedPorts(1025, 8025)
        private val mapper = JsonMapper.builder().findAndAddModules().build()
        private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
        private val processes = mutableListOf<Process>()
        private val temporary = Files.createTempDirectory("cookie-health-flow-")
        private var identityPort = 0
        private var notificationPort = 0
        private var userPort = 0
        private var healthPort = 0
        private lateinit var gateway: ServiceContainer
        private lateinit var userEnvironment: Map<String,String>
        private lateinit var userProcess: Process
        private lateinit var healthEnvironment: Map<String,String>
        private lateinit var healthProcess: Process

        @BeforeAll @JvmStatic fun startServices() {
            DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { db ->
                db.createStatement().use { it.execute("CREATE DATABASE notification")
                    it.execute("CREATE DATABASE health")
                    it.execute("CREATE DATABASE user_service")
                    it.execute("CREATE ROLE health_app LOGIN PASSWORD 'runtime-test-only'")
                    it.execute("CREATE ROLE user_app LOGIN PASSWORD 'runtime-test-only'") }
            }
            identityPort = freePort()
            val key = temporary.resolve("notification-private.jwk")
            Nats.connect(brokerUrl("admin")).use { admin ->
                DevelopmentJetStreamTopology.ensure(admin, "COOKIE_EVENTS", "health-lifecycle-v1",
                    listOf("cookie.events.account.activated.v1", "cookie.events.account.deletion.requested.v1",
                        "cookie.events.user.goal_assessment.requested.v1"))
                val userConsumer = ConsumerConfiguration.builder().json(operatorConfig("user-consumer.json")).build()
                admin.jetStreamManagement().addOrUpdateConsumer("COOKIE_EVENTS", userConsumer)
            }
            val common = mapOf("SPRING_PROFILES_ACTIVE" to "test", "COOKIE_NATS_URL" to brokerUrl("admin"))
            start("identity", common + mapOf("PORT" to identityPort.toString(),
                "COOKIE_NATS_URL" to "nats://${nats.host}:${nats.getMappedPort(4222)}",
                "COOKIE_IDENTITY_DATABASE_URL" to postgres.jdbcUrl, "COOKIE_IDENTITY_DATABASE_USER" to postgres.username,
                "COOKIE_IDENTITY_DATABASE_PASSWORD" to postgres.password,
                "COOKIE_DEV_NOTIFICATION_PRIVATE_KEY_OUTPUT_PATH" to key.toString()))
            awaitService(identityPort)
            val migrationLog = temporary.resolve("notification-migration.log")
            val migration = ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx256m", "-jar", requireNotNull(System.getProperty("cookie.test.notification-jar")),
                "--cookie.notification.mode=migrate").apply {
                environment().putAll(mapOf(
                    "SPRING_FLYWAY_URL" to postgres.jdbcUrl.replace("/identity", "/notification"),
                    "SPRING_FLYWAY_USER" to postgres.username, "SPRING_FLYWAY_PASSWORD" to postgres.password))
                redirectErrorStream(true)
                redirectOutput(migrationLog.toFile())
            }.start()
            processes += migration
            assertThat(migration.waitFor(60, TimeUnit.SECONDS)).withFailMessage("Migration did not terminate").isTrue()
            assertThat(migration.exitValue()).withFailMessage("%s", Files.readString(migrationLog)).isZero()
            // Only long-running services participate in the readiness liveness check.
            processes.remove(migration)
            notificationPort = freePort()
            start("notification", common + mapOf("PORT" to notificationPort.toString(),
                "COOKIE_NOTIFICATION_DATABASE_URL" to postgres.jdbcUrl.replace("/identity", "/notification"),
                "COOKIE_NOTIFICATION_DATABASE_USER" to postgres.username, "COOKIE_NOTIFICATION_DATABASE_PASSWORD" to postgres.password,
                "COOKIE_NOTIFICATION_PRIVATE_KEY_PATH" to key.toString(), "COOKIE_IDENTITY_JWKS_URL" to "http://localhost:$identityPort/v1/auth/jwks",
                "SPRING_DATA_REDIS_HOST" to redis.host, "SPRING_DATA_REDIS_PORT" to redis.getMappedPort(6379).toString(),
                "COOKIE_SMTP_HOST" to mailpit.host, "COOKIE_SMTP_PORT" to mailpit.getMappedPort(1025).toString(),
                "COOKIE_SMTP_STARTTLS_REQUIRED" to "false", "COOKIE_NOTIFICATION_VERIFICATION_LINK_BASE_URL" to "https://cookie.invalid/verify-email"))
            awaitService(notificationPort)
            val signing = ECKeyGenerator(Curve.P_256).keyID("health-receipt").generate()
            val healthCrypto = RSAKeyGenerator(2048).keyID("health-decrypt").generate()
            val userCrypto = RSAKeyGenerator(2048).keyID("user-decrypt").generate()
            fun keyFile(name: String, contents: String): String = Files.writeString(temporary.resolve(name), contents).toString()
            val assessment = common + mapOf(
                "COOKIE_NATS_PROVISION_LOCAL" to "false",
                "COOKIE_IDENTITY_JWKS_URL" to "http://localhost:$identityPort/v1/auth/jwks",
                "COOKIE_HEALTH_RECEIPT_VERIFICATION_KEYS" to keyFile("signing-public.json", JWKSet(signing.toPublicJWK()).toString()),
                "COOKIE_HEALTH_ASSESSMENT_ENCRYPTION_KEYS" to keyFile("health-public.json", JWKSet(healthCrypto.toPublicJWK()).toString()),
                "COOKIE_USER_ASSESSMENT_ENCRYPTION_KEYS" to keyFile("user-public.json", JWKSet(userCrypto.toPublicJWK()).toString()),
            )
            userPort = freePort()
            healthPort = freePort()
            migrate("user","user_service")
            migrate("health","health")
            userEnvironment = assessment + mapOf(
                "COOKIE_NATS_URL" to brokerUrl("user"),
                "PORT" to userPort.toString(), "COOKIE_USER_DATABASE_URL" to database("user_service"),
                "COOKIE_USER_DATABASE_USER" to "user_app", "COOKIE_USER_DATABASE_PASSWORD" to "runtime-test-only",
                "COOKIE_USER_ASSESSMENT_DECRYPTION_KEYS" to keyFile("user-private.json", JWKSet(userCrypto).toString(false)),
            )
            userProcess = start("user", userEnvironment)
            healthEnvironment = assessment + mapOf(
                "COOKIE_NATS_URL" to brokerUrl("health"),
                "PORT" to healthPort.toString(), "COOKIE_HEALTH_DATABASE_URL" to database("health"),
                "COOKIE_HEALTH_DATABASE_USER" to "health_app", "COOKIE_HEALTH_DATABASE_PASSWORD" to "runtime-test-only",
                "COOKIE_HEALTH_RECEIPT_KEY_PATH" to keyFile("signing-private.json", signing.toJSONString()),
                "COOKIE_HEALTH_ASSESSMENT_DECRYPTION_KEYS" to keyFile("health-private.json", JWKSet(healthCrypto).toString(false)),
            )
            healthProcess = start("health",healthEnvironment)
            awaitService(userPort)
            awaitService(healthPort)
            val gatewayConfig = Files.readString(Path.of(requireNotNull(System.getProperty("cookie.test.health-gateway"))))
                .replace("host.docker.internal:8084","host.docker.internal:$healthPort")
                .replace("host.docker.internal:8083","host.docker.internal:$userPort")
                .replace("host.docker.internal:8080","host.docker.internal:$identityPort")
            gateway = ServiceContainer("caddy:2-alpine").withExposedPorts(8085)
                .withExtraHost("host.docker.internal","host-gateway")
                .withCopyToContainer(Transferable.of(gatewayConfig), "/etc/caddy/Caddyfile")
            gateway.start()
        }

        private fun brokerUrl(user: String) = "nats://$user:fixture-only@${nats.host}:${nats.getMappedPort(4222)}"
        private fun database(name: String) = postgres.jdbcUrl.replace("/identity","/$name")

        private fun migrate(service: String, database: String) {
            val log = temporary.resolve("$service-migrate.log")
            val process = ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),"-Xmx192m","-jar",
                requireNotNull(System.getProperty("cookie.test.$service-jar")), "--cookie.$service.mode=migrate").apply {
                environment().putAll(mapOf("SPRING_FLYWAY_URL" to database(database),
                    "SPRING_FLYWAY_USER" to postgres.username,"SPRING_FLYWAY_PASSWORD" to postgres.password))
                redirectErrorStream(true)
                redirectOutput(log.toFile())
            }.start()
            try {
                assertThat(process.waitFor(60,TimeUnit.SECONDS)).isTrue()
                assertThat(process.exitValue()).withFailMessage("%s",Files.readString(log)).isZero()
            } finally { if (process.isAlive) process.destroyForcibly() }
        }

        private fun start(service: String, environment: Map<String, String>): Process {
            val jar = requireNotNull(System.getProperty("cookie.test.$service-jar"))
            val process = ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx384m", "-jar", jar).apply {
                environment().putAll(environment)
                redirectErrorStream(true)
                redirectOutput(temporary.resolve("$service.log").toFile())
            }.start()
            processes += process
            return process
        }

        private fun awaitService(port: Int) {
            await().atMost(Duration.ofSeconds(75)).pollInterval(Duration.ofMillis(250)).until {
                check(processes.all { it.isAlive }) { "A service exited; inspect synthetic-test logs at $temporary" }
                runCatching { get(port, "/readyz").statusCode() == 200 }.getOrDefault(false)
            }
        }

        @AfterAll @JvmStatic fun stopServices() {
            if (::gateway.isInitialized) gateway.stop()
            processes.reversed().forEach { it.destroy(); if (!it.waitFor(10, TimeUnit.SECONDS)) it.destroyForcibly() }
        }
        private fun freePort(): Int = ServerSocket(0).use { it.localPort }
        private fun get(port: Int, path: String, token: String? = null) = request(port, "GET", path, "", token)
        private fun post(port: Int, path: String, body: Any, token: String? = null) = request(port, "POST", path, mapper.writeValueAsString(body), token)
        private fun request(port: Int, method: String, path: String, body: String, token: String? = null,
                            headers: Map<String, String> = emptyMap()): HttpResponse<String> {
            val builder = HttpRequest.newBuilder(URI.create("http://localhost:$port$path")).timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body))
            token?.let { builder.header("Authorization", "Bearer $it") }
            headers.forEach { (name, value) -> builder.header(name, value) }
            return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        }
    }
}
