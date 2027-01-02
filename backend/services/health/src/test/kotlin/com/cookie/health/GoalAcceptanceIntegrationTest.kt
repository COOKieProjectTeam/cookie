package com.cookie.health

import com.cookie.mobile.generated.api.HealthApi
import com.cookie.mobile.generated.api.ProfileApi
import com.cookie.mobile.GoalOnboarding
import com.cookie.mobile.OnboardingStep
import com.cookie.mobile.PendingGoalCommand
import com.cookie.mobile.SecureGoalStore
import com.cookie.mobile.generated.model.ProfilePatch
import com.cookie.mobile.generated.model.ActivityLevel
import com.cookie.mobile.generated.model.Sex
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import java.util.Date
import com.cookie.mobile.generated.model.HealthAssessmentInput
import com.cookie.mobile.generated.model.HealthBatch
import com.cookie.mobile.generated.model.HealthBatchResult
import com.cookie.mobile.generated.model.HealthConnectionInput
import com.cookie.mobile.generated.model.HealthImportItem
import com.cookie.platform.messaging.DevelopmentJetStreamTopology
import io.nats.client.api.ConsumerConfiguration
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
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
import com.nimbusds.jwt.SignedJWT
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.time.temporal.ChronoUnit

/** Runs actual Identity and domain JARs with PostgreSQL, JetStream and SMTP. */
@Tag("integration")
@Testcontainers
class GoalAcceptanceIntegrationTest {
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

    @Test
    fun mobileClientConfirmsBothPreviewsWithoutPolling() = runBlocking<Unit> {
        val token = createAccount()
        val base = "http://localhost:${gateway.getMappedPort(8085)}/v1"
        val engine = CIO.create()
        try {
            val health = HealthApi(baseUrl = base, httpClientEngine = engine).apply { setBearerToken(token) }
            val user = ProfileApi(baseUrl = base, httpClientEngine = engine).apply { setBearerToken(token) }
            val profile = user.getProfile().body()
            var stored: PendingGoalCommand? = null
            var loseResponse = true
            val store = object : SecureGoalStore {
                override suspend fun load(owner: String) = stored
                override suspend fun replace(owner: String, pending: PendingGoalCommand?) {
                    if (pending == null && stored is PendingGoalCommand.Accept && loseResponse) {
                        loseResponse = false
                        throw java.io.IOException("Interrupted before recording receipt")
                    }
                    stored = pending
                }
            }
            var phoneZone = "Asia/Tokyo"
            fun coordinator() = GoalOnboarding(profile.userId, user, health, store) { phoneZone }
            val client = coordinator()
            val opened = (client.resume() as OnboardingStep.ProfileRequired).profile
            assertThat(opened.timezone).isEqualTo(phoneZone)
            assertThat(opened.version).isEqualTo(profile.version + 1)
            assertThat((client.resume() as OnboardingStep.ProfileRequired).profile.version).isEqualTo(opened.version)
            val saved = client.saveProfile(ProfilePatch(
                version = opened.version, sex = Sex.MALE, birthDate = kotlinx.datetime.LocalDate(1996, 1, 1),
                heightCm = 180.0, activityLevel = ActivityLevel.ACTIVE, timezone = "UTC",
                dietPreferences = setOf(com.cookie.mobile.generated.model.DietType.GLUTEN_FREE),
                allergies = setOf(com.cookie.mobile.generated.model.Allergen.MILK),
            )) as OnboardingStep.Health
            assertThat(user.getProfile().body().timezone).isEqualTo(phoneZone)
            assertThat(saved.state.nextStep.value).isEqualTo("HEALTH_GOAL")
            val input = HealthAssessmentInput(
                HealthAssessmentInput.Purpose.INITIAL, saved.state.profileVersion, 0, 0.0, false, 70.0,
                kotlin.time.Instant.fromEpochMilliseconds(System.currentTimeMillis() - 1000), 0,
            )
            val preview = client.preview(input)
            assertThat(runCatching { client.confirm(preview) }.exceptionOrNull()).isInstanceOf(java.io.IOException::class.java)
            assertThat(stored).isInstanceOf(PendingGoalCommand.Accept::class.java)
            val accepted = (coordinator().resume() as OnboardingStep.Health).state
            assertThat(accepted.nextStep.value).isEqualTo("DONE")
            assertThat(accepted.goalRevision).isOne()
            assertThat(stored).isNull()
            val recalc = client.preview(input.copy(purpose = HealthAssessmentInput.Purpose.RECALC,
                goalRevision = accepted.goalRevision, measuredAt = null, measurementOffsetMinutes = null, currentWeightKg = null))
            assertThat((client.confirm(recalc) as OnboardingStep.Health).state.goalRevision).isEqualTo(2)
            assertThat(health.listWeightMeasurements().body().items).hasSize(1)
            assertThat(health.listHealthGoals().body().items).hasSize(2)
            phoneZone = "Europe/Paris"
            client.activeSteps().first()
            val synced = user.getProfile().body()
            assertThat(synced.timezone).isEqualTo(phoneZone)
            assertThat(synced.version).isEqualTo(saved.state.profileVersion + 1)
            assertThat(synced.dietPreferences).containsExactly(com.cookie.mobile.generated.model.DietType.GLUTEN_FREE)
            assertThat(synced.allergies).containsExactly(com.cookie.mobile.generated.model.Allergen.MILK)
            assertThat(synced.heightCm).isEqualTo(180.0)
            deleteAccount(token)
        } finally {
            engine.close()
        }
    }

    private fun saveProfile(token: String, height: Int = 180): Long {
        val version = mapper.readTree(get(userPort, "/v1/me/profile", token).body()).path("version").asLong()
        val result = request(userPort, "PATCH", "/v1/me/profile", """{"version":$version,"sex":"MALE",
            "birthDate":"1996-01-01","heightCm":$height,"activityLevel":"INACTIVE","timezone":"UTC",
            "dietPreferences":["BALANCED","GLUTEN_FREE"],"allergies":["MILK"]}""", token, keyed(UUID.randomUUID()))
        assertThat(result.statusCode()).withFailMessage(result.body()).isEqualTo(200)
        return mapper.readTree(result.body()).path("version").asLong()
    }

    @Test
    fun lostResponseStaleProfileAndOwnershipThroughGateway() {
        val token = createAccount()
        val other = createAccount()
        saveProfile(token)
        saveProfile(other)
        val port = gateway.getMappedPort(8085)
        val path = "/v1/health/goals/acceptances"
        val initial = input(token, "INITIAL", 0, true)
        val wrongDay = initial + mapOf("measuredAt" to "0001-01-01T00:00:00Z", "measurementOffsetMinutes" to -60)
        assertThat(post(port, "/v1/health/nutrition-assessments", wrongDay, token).statusCode()).isEqualTo(400)
        for ((target, rate) in listOf(40 to -0.25, 1 to -0.25, 800 to 0.25)) {
            val result = post(port, "/v1/health/nutrition-assessments", initial + mapOf(
                "targetWeightKg" to target, "weeklyChangeKg" to rate), token)
            if (result.statusCode() != 400) {
                assertThat(result.statusCode()).isEqualTo(200)
                assertThat(mapper.readTree(result.body()).path("outcome").asString()).isEqualTo("NO_CALORIE_GOAL")
            }
        }
        fun body(data: Map<String,Any>, consent: Boolean = false) = mapper.writeValueAsString(mapOf(
            "input" to data, "receipt" to preview(token, data).path("receipt").asString(), "acceptWithoutNumbers" to consent))
        fun send(data: String, key: UUID = UUID.randomUUID(), bearer: String = token) =
            request(port, "POST", path, data, bearer, keyed(key))
        val stale = body(initial)
        assertThat(send(stale, bearer = other).statusCode()).isEqualTo(409)
        val version = saveProfile(token, 181)
        assertThat(send(stale).statusCode()).isEqualTo(409)
        assertThat(count("health", "goal_versions")).isZero()
        assertThat(count("health", "weight_measurements")).isZero()
        val data = body(initial + mapOf("profileVersion" to version, "waterMl" to 1600))
        val key = UUID.randomUUID()
        val reply = send(data, key)
        assertThat(reply.statusCode()).withFailMessage(reply.body()).isEqualTo(200)
        val state = mapper.readTree(reply.body())
        assertThat(state.path("goalRevision").asLong()).isOne()
        assertThat(state.path("hydrationRevision").asLong()).isOne()
        assertThat(state.path("profileVersion").asLong()).isEqualTo(version)
        assertThat(count("health","weight_measurements")).isOne()
        assertThat(count("health","goal_versions")).isEqualTo(2)
        assertThat(initialWeightRequests()).isZero()
        assertThat(count("user_service","accepted_goal_versions")).isZero()
        assertThat(send(data).statusCode()).isEqualTo(409)
        assertThat(send(data.replace("1600", "1800"), key).statusCode()).isEqualTo(409)
        await().atMost(Duration.ofSeconds(30)).until {
            mapper.readTree(get(userPort, "/v1/me/profile", token).body()).path("onboardingCompleted").asBoolean()
        }
        stopProcess(userProcess)
        try {
            assertThat(mapper.readTree(send(data, key).body())).isEqualTo(state)
            assertThat(get(port, "/v1/health/goals", token).statusCode()).isEqualTo(503)
        } finally {
            userProcess = start("user", userEnvironment)
            awaitService(userPort)
        }
        val water = request(port, "PUT", "/v1/health/goals/water", """{"hydrationRevision":1,"targetMl":2100}""",
            token, keyed(UUID.randomUUID()))
        assertThat(water.statusCode()).isEqualTo(200)
        val recalc = input(token, "RECALC", 1, false)
        val explicit = body(recalc, true)
        assertThat(send(mapper.writeValueAsString(mapper.readTree(explicit).properties().associate {
            it.key to if (it.key == "acceptWithoutNumbers") false else it.value
        })).statusCode()).isEqualTo(400)
        val changed = send(explicit)
        assertThat(changed.statusCode()).withFailMessage(changed.body()).isEqualTo(200)
        val goal = mapper.readTree(changed.body())
        assertThat(goal.path("latest").path("outcome").asString()).isEqualTo("NO_CALORIE_GOAL")
        assertThat(goal.path("latest").path("calories").isObject).isFalse()
        assertThat(goal.path("hydration").path("targetMl").asInt()).isEqualTo(2100)
        val profile = mapper.readTree(get(userPort, "/v1/me/profile", token).body())
        assertThat(profile.path("dietPreferences").toString()).contains("GLUTEN_FREE")
        assertThat(profile.path("allergies").toString()).contains("MILK")
        assertThat(count("health", "message_quarantine")).isZero()
        deleteAccount(token)
        requestDeletion(other)
        assertThat(count("health","goal_versions")).isZero()
        assertThat(send(data, key).statusCode()).isIn(401, 404)
    }

    private fun requestDeletion(accountToken: String) {
        val deletion = request(identityPort,"POST","/v1/auth/account-deletion-requests",
            mapper.writeValueAsString(mapOf("currentPassword" to PASSWORD)),accountToken,keyed(UUID.randomUUID()))
        assertThat(deletion.statusCode()).isEqualTo(202)
        await().alias("Health account deletion").atMost(Duration.ofSeconds(20)).until {
            get(healthPort, "/v1/health/weight", accountToken).statusCode() == 404
        }
    }

    private fun deleteAccount(accountToken: String) {
        requestDeletion(accountToken)
        assertThat(count("health","weight_measurements")).isZero()
        await().atMost(Duration.ofSeconds(20)).until { count("user_service","accepted_goal_versions")==0 }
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
        val access = mapper.readTree(login.body()).path("accessToken").asString()
        // The authorized bootstrap GET can precede delivery of account.activated.
        // Confirm that locale has converged before signing a version-bound assessment.
        await().atMost(Duration.ofSeconds(30)).until {
            mapper.readTree(get(userPort, "/v1/me/profile", access).body()).path("locale").asString() == "en"
        }
        return access
    }

    private fun input(token: String, purpose: String, revision: Long, standard: Boolean): Map<String,Any> {
        val profile = mapper.readTree(get(userPort,"/v1/me/profile",token).body())
        return mapOf("purpose" to purpose, "profileVersion" to profile.path("version").asLong(),
            "goalRevision" to revision, "weeklyChangeKg" to 0, "individualApproach" to !standard) +
            if (purpose == "INITIAL") mapOf("currentWeightKg" to 85,
                "measuredAt" to Instant.now().minusSeconds(1).truncatedTo(ChronoUnit.MICROS).toString(),
                "measurementOffsetMinutes" to 180) else emptyMap()
    }

    private fun preview(token: String, input: Map<String,Any>): JsonNode {
        val response = post(gateway.getMappedPort(8085),"/v1/health/nutrition-assessments",input,token)
        assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(200)
        return mapper.readTree(response.body())
    }

    private fun stopProcess(process: Process) {
        process.destroyForcibly()
        assertThat(process.waitFor(15, TimeUnit.SECONDS)).isTrue()
        processes.remove(process)
    }

    private fun restartHealth() {
        healthProcess = start("health", healthEnvironment)
        awaitService(healthPort)
    }

    private fun initialWeightRequests(): Int =
        DriverManager.getConnection(database("user_service"),postgres.username,postgres.password).use { db ->
            db.createStatement().use { query ->
                query.executeQuery("SELECT count(*) FROM outbox_events WHERE event_type='user.initial_weight.requested'")
                    .use { rows -> check(rows.next()); rows.getInt(1) }
            }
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
                {user: health, password: fixture-only, permissions: ${operatorConfig("health-nats-permissions.json")}},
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
                val health = ConsumerConfiguration.builder().json(operatorConfig("health-consumer.json")).build()
                DevelopmentJetStreamTopology.ensure(admin, "COOKIE_EVENTS",
                    requireNotNull(health.durable), requireNotNull(health.filterSubjects))
                val weights = ConsumerConfiguration.builder().json(operatorConfig("health-initial-weight-consumer.json")).build()
                for (consumer in listOf(health, weights, ConsumerConfiguration.builder().json(operatorConfig("user-consumer.json")).build())) {
                    admin.jetStreamManagement().addOrUpdateConsumer("COOKIE_EVENTS", consumer)
                }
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
            fun keyFile(name: String, contents: String): String = Files.writeString(temporary.resolve(name), contents).toString()
            val assessment = common + mapOf(
                "COOKIE_NATS_PROVISION_LOCAL" to "false",
                "COOKIE_IDENTITY_JWKS_URL" to "http://localhost:$identityPort/v1/auth/jwks",
                "COOKIE_HEALTH_RECEIPT_VERIFICATION_KEYS" to keyFile("signing-public.json", JWKSet(signing.toPublicJWK()).toString()),
                "COOKIE_HEALTH_ASSESSMENT_ENCRYPTION_KEYS" to keyFile("health-public.json", JWKSet(healthCrypto.toPublicJWK()).toString()),
            )
            userPort = freePort()
            healthPort = freePort()
            migrate("user","user_service")
            migrate("health","health")
            val workload = ECKeyGenerator(Curve.P_256).keyID("workload").generate()
            val jwt = SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES256).keyID(workload.keyID)
                .type(JOSEObjectType("workload+jwt")).build(), JWTClaimsSet.Builder()
                .issuer("https://workloads.test").subject("health").audience("user").issueTime(Date())
                .expirationTime(Date.from(Instant.now().plusSeconds(300))).build())
                .apply { sign(ECDSASigner(workload)) }.serialize()
            userEnvironment = assessment + mapOf(
                "COOKIE_WORKLOAD_ISSUER" to "https://workloads.test",
                "COOKIE_WORKLOAD_JWKS_PATH" to keyFile("workload.json", JWKSet(workload.toPublicJWK()).toString()),
                "COOKIE_NATS_URL" to brokerUrl("user"),
                "PORT" to userPort.toString(), "COOKIE_USER_DATABASE_URL" to database("user_service"),
                "COOKIE_USER_DATABASE_USER" to "user_app", "COOKIE_USER_DATABASE_PASSWORD" to "runtime-test-only",
            )
            userProcess = start("user", userEnvironment)
            healthEnvironment = assessment + mapOf(
                "COOKIE_HEALTH_USER_ORIGIN" to "http://localhost:$userPort",
                "COOKIE_HEALTH_USER_TOKEN_PATH" to keyFile("workload.token", jwt),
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
