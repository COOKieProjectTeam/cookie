package com.cookie.testing

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.containers.GenericContainer
import org.testcontainers.images.builder.Transferable
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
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
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.Date
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

@Tag("process-e2e")
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class ServiceProcesses {
    protected val root = Path.of(requireNotNull(System.getProperty("cookie.test.root")))
    protected val mapper = JsonMapper.builder().findAndAddModules().build()
    protected val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
    protected val processes = mutableMapOf<String, Process>()
    protected val ports = mutableMapOf<String, Int>()
    protected lateinit var work: Path

    @BeforeAll
    fun startServices(@TempDir directory: Path) {
        work = directory
        val services = listOf("identity", "notification", "user", "health", "nutrition", "progress")
        for (service in services) provision(service)
        for (service in services) migrate(service)
        for (owner in listOf("user", "nutrition")) {
            if (owner == "nutrition") repeat(2) { runSqlFile(owner, "runtime-grants.sql") }
            runSqlFile(owner, "progress-capture.sql")
            if (owner == "nutrition") runSqlFile(owner, "progress-capture.sql")
            val prefix = "COOKIE_" + owner.uppercase() + "_"
            val mode = if (owner == "nutrition") "--progress-commit-worker" else "--cookie.user.mode=progress-capture"
            launch(owner, "$owner-capture", mapOf(
                prefix + "DATABASE_URL" to database(owner),
                prefix + "CAPTURE_USER" to owner + "_progress_capture",
                prefix + "CAPTURE_PASSWORD" to RUNTIME_PASSWORD,
                prefix + "REPLICATION_USER" to owner + "_progress_replication",
                prefix + "REPLICATION_PASSWORD" to RUNTIME_PASSWORD,
            ), mode)
        }
        val emailKey = directory.resolve("email-private.jwk")
        start("identity", mapOf(
            "SPRING_FLYWAY_ENABLED" to "false",
            "COOKIE_DEV_NOTIFICATION_PRIVATE_KEY_OUTPUT_PATH" to emailKey.toString(),
        ))
        start("notification", mapOf(
            "COOKIE_NOTIFICATION_PRIVATE_KEY_PATH" to emailKey.toString(),
            "SPRING_DATA_REDIS_HOST" to redis.host,
            "SPRING_DATA_REDIS_PORT" to redis.getMappedPort(6379).toString(),
            "COOKIE_SMTP_HOST" to mailpit.host,
            "COOKIE_SMTP_PORT" to mailpit.getMappedPort(1025).toString(),
            "COOKIE_SMTP_STARTTLS_REQUIRED" to "false",
            "COOKIE_FCM_ENABLED" to "false",
        ))
        val receipt = ECKeyGenerator(Curve.P_256).keyID("progress-test-receipt").generate()
        val healthKey = RSAKeyGenerator(2048).keyID("progress-test-health").generate()
        fun key(name: String, value: String) = Files.writeString(directory.resolve("$name.json"), value).toString()
        val receiptKeys = key("receipt-public", JWKSet(receipt.toPublicJWK()).toString())
        val worker = ECKeyGenerator(Curve.P_256).keyID("test-health-workload").generate()
        val issuer = "https://workloads.test"
        start("user", mapOf(
            "COOKIE_WORKLOAD_ISSUER" to issuer,
            "COOKIE_WORKLOAD_JWKS_PATH" to key("workload-public", JWKSet(worker.toPublicJWK()).toString()),
            "COOKIE_HEALTH_RECEIPT_VERIFICATION_KEYS" to receiptKeys,
            "COOKIE_HEALTH_ASSESSMENT_ENCRYPTION_KEYS" to key("health-public", JWKSet(healthKey.toPublicJWK()).toString()),
        ))
        fun userCredential(subject: String) = SignedJWT(
            JWSHeader.Builder(JWSAlgorithm.ES256).keyID(worker.keyID).type(JOSEObjectType("workload+jwt")).build(),
            JWTClaimsSet.Builder().audience("user").issuer(issuer).subject(subject).jwtID(UUID.randomUUID().toString())
                .issueTime(Date()).expirationTime(Date.from(Instant.now().plusSeconds(290))).build(),
        ).also { it.sign(ECDSASigner(worker)) }.serialize()
        start("health", mapOf(
            "COOKIE_HEALTH_RECEIPT_VERIFICATION_KEYS" to receiptKeys,
            "COOKIE_HEALTH_RECEIPT_KEY_PATH" to key("receipt-private", receipt.toJSONString()),
            "COOKIE_HEALTH_ASSESSMENT_DECRYPTION_KEYS" to key("health-private", JWKSet(healthKey).toString(false)),
        ))
        val keys = call("identity", "/v1/auth/jwks")
        expect(keys, 200)
        start("nutrition", mapOf(
            "COOKIE_IDENTITY_JWKS_PATH" to key("identity-public", keys.body()),
            "COOKIE_NUTRITION_USER_ORIGIN" to "http://127.0.0.1:" + ports.getValue("user"),
            "COOKIE_NUTRITION_USER_TOKEN_PATH" to key("nutrition-user-token", userCredential("nutrition")),
        ))
        start("progress")
    }

    @AfterAll
    fun stopServices() {
        for (process in processes.values.reversed()) {
            process.destroy()
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
        }
    }

    protected fun registerAndLogin(): String {
        val attempt = UUID.randomUUID()
        val email = "progress-$attempt@example.ru"
        val proof = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
        expect(call("identity", "/v1/auth/email/register", method = "POST", body = mapOf(
            "registrationAttemptId" to attempt, "email" to email, "password" to ACCOUNT_PASSWORD,
            "registrationProof" to proof, "locale" to "en",
        )), 202)
        fun mail(path: String) = json(request(URI("http://" + mailpit.host + ":" + mailpit.getMappedPort(8025) + path)))
        fun verificationMail() = mail("/api/v1/messages").path("messages").firstOrNull { row ->
            row.path("To").any { it.path("Address").stringValue() == email }
        }
        await().atMost(Duration.ofSeconds(60)).until { verificationMail() != null }
        val id = requireNotNull(verificationMail()).path("ID").stringValue()
        val message = mail("/api/v1/message/$id").path("Text").stringValue()
        val encodedToken = message.lineSequence().first { "#token=" in it }.substringAfter("#token=")
        expect(call("identity", "/v1/auth/email/verification/confirm", method = "POST", body = mapOf(
            "token" to URLDecoder.decode(encodedToken, StandardCharsets.UTF_8), "registrationProof" to proof,
        )), 204)
        return json(call("identity", "/v1/auth/email/login", method = "POST", body = mapOf(
            "email" to email, "password" to ACCOUNT_PASSWORD, "deviceId" to "progress-e2e",
        ))).path("accessToken").stringValue()
    }

    protected fun database(service: String) = postgres.jdbcUrl.substringBeforeLast('/') + "/" + service
    protected fun runtimeRole(service: String) = if (service in setOf("nutrition","food_catalog")) service + "_runtime" else service + "_app"
    protected fun <T> db(service: String, action: (Connection) -> T): T =
        DriverManager.getConnection(database(service), postgres.username, postgres.password).use(action)

    protected fun provision(service: String) {
        db("postgres") { connection ->
            connection.createStatement().use { sql ->
                sql.execute("CREATE DATABASE \"$service\"")
                sql.execute("REVOKE CONNECT ON DATABASE \"$service\" FROM PUBLIC")
                val roles = mutableListOf(runtimeRole(service))
                if (service in setOf("user", "nutrition")) roles += listOf(service + "_progress_capture", service + "_progress_replication")
                for (role in roles) {
                    val replication = if (role.endsWith("_replication")) "REPLICATION" else "NOREPLICATION"
                    sql.execute("CREATE ROLE $role LOGIN $replication PASSWORD '$RUNTIME_PASSWORD'")
                    sql.execute("GRANT CONNECT ON DATABASE \"$service\" TO $role")
                }
            }
        }
    }

    protected fun migrate(service: String) {
        if (service == "identity" || service == "nutrition" || service == "food_catalog") {
            val location = root.resolve("backend/services/$service/src/main/resources/db/migration")
            Flyway.configure().dataSource(database(service), postgres.username, postgres.password)
                .locations("filesystem:$location").load().migrate()
            if (service == "identity") db(service) { connection ->
                connection.createStatement().use {
                    it.execute("GRANT USAGE ON SCHEMA public TO identity_app")
                    it.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO identity_app")
                    it.execute("REVOKE ALL ON flyway_schema_history FROM identity_app")
                    it.execute("GRANT USAGE, SELECT, UPDATE ON ALL SEQUENCES IN SCHEMA public TO identity_app")
                }
            }
        } else {
            val name = "$service-migration"
            val process = launch(service, name, mapOf(
                "SPRING_FLYWAY_URL" to database(service), "SPRING_FLYWAY_USER" to postgres.username,
                "SPRING_FLYWAY_PASSWORD" to postgres.password,
            ), "--cookie.$service.mode=migrate")
            assertThat(process.waitFor(90, TimeUnit.SECONDS)).describedAs("$name timeout").isTrue()
            assertThat(process.exitValue()).withFailMessage("%s", Files.readString(work.resolve("$name.log"))).isZero()
            processes.remove(name)
        }
    }

    protected fun runSqlFile(service: String, filename: String) {
        val source = root.resolve("backend/services/$service/ops/$filename")
        val destination = "/tmp/$service-$filename"
        postgres.copyFileToContainer(Transferable.of(Files.readAllBytes(source)), destination)
        val result = postgres.execInContainer("psql", "-X", "-U", postgres.username, "-d", service,
            "-v", "ON_ERROR_STOP=1", "-f", destination)
        assertThat(result.exitCode).withFailMessage("%s", result.stderr).isZero()
    }

    // Retain both credentials when a test restarts Nutrition or starts a peer.
    private var nutritionEnvironment: Map<String, String> = emptyMap()

    protected fun start(service: String, additions: Map<String, String> = emptyMap(), instance: String = service) {
        val port = ServerSocket(0).use { it.localPort }
        ports[instance] = port
        val prefix = "COOKIE_" + (if (service == "food_catalog") "CATALOG" else service.uppercase()) + "_"
        val env = mapOf(
            "SPRING_PROFILES_ACTIVE" to "test", "PORT" to port.toString(),
            prefix + "DATABASE_URL" to database(service), prefix + "DATABASE_USER" to runtimeRole(service),
            prefix + "DATABASE_PASSWORD" to RUNTIME_PASSWORD, "COOKIE_NATS_URL" to "nats://" + nats.host + ":" + nats.getMappedPort(4222),
            "COOKIE_IDENTITY_JWKS_URL" to "http://127.0.0.1:" + ports.getValue("identity") + "/v1/auth/jwks",
        )
        if (service == "nutrition" && "COOKIE_NUTRITION_USER_ORIGIN" in additions) nutritionEnvironment = additions
        val defaults = if (service == "nutrition") nutritionEnvironment else emptyMap()
        launch(service, instance, env + defaults + additions)
        await().atMost(Duration.ofSeconds(90)).until {
            checkAlive()
            runCatching { call(instance, "/readyz").statusCode() == 200 }.getOrDefault(false)
        }
    }

    protected fun launch(service: String, name: String, env: Map<String, String>, vararg args: String): Process {
        val jar = requireNotNull(System.getProperty("cookie.test.$service-jar"))
        val command = listOf(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-Xmx192m", "-XX:ActiveProcessorCount=2", "-jar", jar) + args
        return ProcessBuilder(command).apply {
            environment().putAll(env)
            environment().remove("COOKIE_OFF_CONTACT")
            redirectErrorStream(true)
            redirectOutput(work.resolve("$name.log").toFile())
        }.start().also { processes[name] = it }
    }

    protected fun checkAlive() {
        for ((name, process) in processes) check(process.isAlive) {
            "$name exited with code " + process.exitValue() + ". See " + work.resolve("$name.log")
        }
    }

    protected fun eventually(description: String, assertion: () -> Unit) {
        await().alias(description).atMost(Duration.ofSeconds(75)).untilAsserted {
            checkAlive()
            assertion()
        }
    }

    protected fun call(service: String, path: String, token: String? = null, method: String = "GET",
                     body: Any? = null, keyed: Boolean = false): HttpResponse<String> =
        request(URI("http://127.0.0.1:" + ports.getValue(service) + path), token, method, body, keyed)

    protected fun request(uri: URI, token: String? = null, method: String = "GET", body: Any? = null,
                        keyed: Boolean = false): HttpResponse<String> {
        val content = body?.let { HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(it)) }
            ?: HttpRequest.BodyPublishers.noBody()
        val builder = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(12))
            .header("Content-Type", "application/json").method(method, content)
        token?.let { builder.header("Authorization", "Bearer $it") }
        if (keyed) builder.header("Idempotency-Key", UUID.randomUUID().toString())
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    protected fun json(response: HttpResponse<String>): JsonNode {
        expect(response, 200)
        return mapper.readTree(response.body())
    }

    protected fun expect(response: HttpResponse<String>, status: Int) {
        assertThat(response.statusCode()).withFailMessage("%s %s returned %s, expected %s",
            response.request().method(), response.uri().path, response.statusCode(), status).isEqualTo(status)
    }

    companion object {
        const val RUNTIME_PASSWORD = "progress-local-runtime"
        const val ACCOUNT_PASSWORD = "Progress-Integration-Test-2026"
        @Container @JvmStatic val postgres = PostgreSQLContainer("postgres:18.6-alpine3.24")
            // Ten independent JVM connection pools plus the two WAL readers share this test cluster.
            .withDatabaseName("postgres").withCommand("postgres", "-c", "wal_level=logical", "-c", "max_connections=160")
        @Container @JvmStatic val nats = TestService("nats:2.14.6-alpine3.22").withCommand("-js").withExposedPorts(4222)
        @Container @JvmStatic val redis = TestService("redis:8.2-alpine").withExposedPorts(6379)
        @Container @JvmStatic val mailpit = TestService("axllent/mailpit:v1.31.0").withExposedPorts(1025, 8025)
        class TestService(image: String) : GenericContainer<TestService>(image)
    }
}
