package com.cookie.notification

import com.cookie.notification.messaging.NotificationEventHandler
import io.nats.client.Nats
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.testcontainers.containers.GenericContainer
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

/** Runs the actual producer and consumer JARs, migrations, transport and SMTP adapter. */
@Tag("integration")
@Testcontainers
class IdentityToNotificationIntegrationTest {
    @Test
    fun `a pending deletion outliving the outbox and stream still erases local data`() {
        val account = UUID.randomUUID()
        val deletion = UUID.randomUUID()
        notificationSql("INSERT INTO settings (user_id) VALUES ('$account')")
        // Simulate a consumer recovering after both retention windows. Only the
        // original Identity ledger remains. The two real processes communicate via JetStream.
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { db ->
            db.createStatement().use { sql ->
                sql.execute("""WITH pending AS (
                    INSERT INTO accounts (id, created_at, status)
                    VALUES ('$account', now() - interval '100 days', 'DELETION_PENDING') RETURNING id
                )
                INSERT INTO account_deletion_requests (id, account_id, idempotency_key, status, requested_at)
                SELECT '$deletion', id, gen_random_uuid(), 'DELETION_PENDING', now() - interval '60 days'
                FROM pending""")
            }
        }
        await().atMost(Duration.ofSeconds(15)).until {
            notificationCount("account_tombstones WHERE user_id='$account' AND deletion_request_id='$deletion'") == 1L
        }
        assertThat(notificationCount("settings WHERE user_id='$account'")).isZero()
        val eventId = DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { db ->
            db.createStatement().use { sql ->
                sql.executeQuery("SELECT replay_event_id FROM account_deletion_requests WHERE id='$deletion'").use {
                    check(it.next())
                    it.getObject(1, UUID::class.java)
                }
            }
        }
        assertThat(eventId).isNotEqualTo(deletion)
        assertThat(notificationCount("inbox_events WHERE event_id='$eventId'")).isOne()
    }

    @Test
    fun `registration delivers encrypted email then authenticated preferences and deletion work`() {
        val attempt = UUID.randomUUID()
        val email = "notification-${attempt.toString().take(8)}@example.ru"
        val password = "Integration-Strong-Password-2026"
        val proof = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
        val registration = mapOf("registrationAttemptId" to attempt.toString(), "email" to email,
            "password" to password, "registrationProof" to proof, "locale" to "en")
        // Fail after the handler's inbox INSERT: neither its transaction nor the broker ACK may survive.
        notificationSql("""CREATE FUNCTION test_queue_failure() RETURNS trigger LANGUAGE plpgsql AS
            'BEGIN RAISE EXCEPTION ''synthetic queue failure''; END'""")
        notificationSql("CREATE TRIGGER test_queue_failure BEFORE INSERT ON delivery_jobs FOR EACH ROW EXECUTE FUNCTION test_queue_failure()")
        try {
            assertThat(post(identityPort, "/v1/auth/email/register", registration).statusCode()).isEqualTo(202)
            Nats.connect("nats://${nats.host}:${nats.getMappedPort(4222)}").use { connection ->
                await().atMost(Duration.ofSeconds(20)).until {
                    val consumer = connection.jetStreamManagement().getConsumerInfo("COOKIE_EVENTS", NotificationEventHandler.CONSUMER)
                    consumer.numAckPending > 0 && consumer.redelivered > 0
                }
            }
            assertThat(notificationCount("inbox_events WHERE event_type='notification.email.requested'")).isZero()
            assertThat(notificationCount("delivery_jobs")).isZero()
            assertThat(mailCount()).isZero()
        } finally {
            notificationSql("DROP TRIGGER test_queue_failure ON delivery_jobs")
            notificationSql("DROP FUNCTION test_queue_failure()")
        }
        awaitMailCount(1)
        val mailId = mapper.readTree(get(mailpit.getMappedPort(8025), "/api/v1/messages").body()).path("messages")[0].path("ID").stringValue()
        val mail = mapper.readTree(get(mailpit.getMappedPort(8025), "/api/v1/message/$mailId").body())
        val text = mail.path("Text").stringValue()
        assertThat(text).contains("https://cookie.invalid/verify-email#token=")
        assertThat(text).doesNotContain(proof)
        val token = URLDecoder.decode(text.lineSequence().first { it.contains("#token=") }.substringAfter("#token="), StandardCharsets.UTF_8)
        assertThat(post(identityPort, "/v1/auth/email/verification/confirm", mapOf("token" to token, "registrationProof" to proof)).statusCode())
            .isEqualTo(204)
        val login = post(identityPort, "/v1/auth/email/login", mapOf("email" to email, "password" to password, "deviceId" to "notification-integration"))
        assertThat(login.statusCode()).isEqualTo(200)
        awaitMailCount(2)
        assertThat(latestMessage(email)).contains("Новый вход", "New sign-in to Ritoma").doesNotContain("https://")
        val jwt = mapper.readTree(login.body()).path("accessToken").stringValue()
        val initial = get(notificationPort, "/v1/notifications/settings", jwt)
        assertThat(initial.statusCode()).isEqualTo(200)
        assertThat(mapper.readTree(initial.body()).hasNonNull("timezone")).isFalse()

        checkSettingsReplay(jwt)

        val first = patchSettings(jwt, 3, """{"timezone":"Europe/London","locale":"en","food":{"enabled":false}}""")
        assertThat(first.statusCode()).isEqualTo(200)
        val patch = patchSettings(jwt, 4, """{"water":{"enabled":false}}""")
        assertThat(patch.statusCode()).isEqualTo(200)
        assertThat(mapper.readTree(patch.body()).path("locale").stringValue()).isEqualTo("en")
        assertThat(mapper.readTree(patch.body()).path("food").path("enabled").booleanValue()).isFalse()
        for (invalid in listOf("""{"timezone":null,"water":{"enabled":true}}""", """{"food":{}}""",
            """{"timezone":"fake/zone"}""", """{"food":{"inactiveForMinutes":1.5}}""", """{"water":{"enabled":"false"}}""",
            """{"water":{"enabled":true},"userId":"untrusted"}""")) {
            assertThat(patchSettings(jwt, 5, invalid).statusCode()).isEqualTo(400)
        }
        assertThat(get(notificationPort, "/v1/notifications/settings").statusCode()).isEqualTo(401)
        assertThat(get(notificationPort, "/v1/healthz").statusCode()).isEqualTo(404)

        val device = mapOf("platform" to "ANDROID", "deviceId" to "test-device", "token" to "synthetic-fcm-token")
        assertThat(post(notificationPort, "/v1/notifications/devices", device + ("token" to 123), jwt).statusCode()).isEqualTo(400)
        assertThat(post(notificationPort, "/v1/notifications/devices", device, jwt).statusCode()).isEqualTo(201)
        assertThat(post(notificationPort, "/v1/notifications/devices", device, jwt).statusCode()).isEqualTo(200)

        val secondJwt = registerAnotherAccount(password)
        awaitMailCount(4)
        val secondSettings = get(notificationPort, "/v1/notifications/settings", secondJwt)
        assertThat(mapper.readTree(secondSettings.body()).path("food").path("enabled").booleanValue()).isTrue()
        val movedDevice = device + ("deviceId" to "second-device")
        assertThat(post(notificationPort, "/v1/notifications/devices", movedDevice, secondJwt).statusCode()).isEqualTo(201)
        assertThat(request(notificationPort, "DELETE", "/v1/notifications/devices/second-device", "", jwt).statusCode()).isEqualTo(404)
        assertThat(request(notificationPort, "DELETE", "/v1/notifications/devices/test-device", "", jwt).statusCode()).isEqualTo(204)
        assertThat(request(notificationPort, "DELETE", "/v1/notifications/devices/second-device", "", secondJwt).statusCode()).isEqualTo(204)
        checkDeviceRemoval(jwt, secondJwt)

        // Re-publish the exact real producer envelope: inbox + delivery dedup survive broker replay.
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { db ->
            db.prepareStatement("SELECT event_id,payload::text FROM outbox_events WHERE event_type='notification.email.requested'").use { statement ->
                statement.executeQuery().use { rows ->
                    check(rows.next())
                    val payload = rows.getString(2)
                    assertThat(payload).doesNotContain(email).doesNotContain(token)
                }
            }
        }
        Nats.connect("nats://${nats.host}:${nats.getMappedPort(4222)}").use { connection ->
            val manager = connection.jetStreamManagement()
            val original = manager.getFirstMessage("COOKIE_EVENTS", "cookie.events.notification.email.requested.v1")
            val replay = connection.jetStream().publish(original.subject, original.data)
            await().atMost(Duration.ofSeconds(15)).until {
                manager.getConsumerInfo("COOKIE_EVENTS", NotificationEventHandler.CONSUMER).ackFloor.streamSequence >= replay.seqno
            }
        }
        val deletion = request(identityPort, "POST", "/v1/auth/account-deletion-requests", mapper.writeValueAsString(mapOf("currentPassword" to password)), jwt,
            mapOf("Idempotency-Key" to UUID.randomUUID().toString()))
        assertThat(deletion.statusCode()).isEqualTo(202)
        await().atMost(Duration.ofSeconds(20)).until { get(notificationPort, "/v1/notifications/settings", jwt).statusCode() == 403 }
        assertThat(request(notificationPort, "DELETE", "/v1/notifications/device-registrations/${UUID.randomUUID()}", "", jwt)
            .statusCode()).isEqualTo(403)
        assertThat(get(notificationPort, "/v1/notifications/settings", secondJwt).statusCode()).isEqualTo(200)
        assertThat(mailCount()).isEqualTo(4)
        verifyMailboxActions(password)
    }

    private fun latestMessage(email: String): String {
        val messages = mapper.readTree(get(mailpit.getMappedPort(8025), "/api/v1/messages").body()).path("messages")
        val id = messages.first { message -> message.path("To").any { it.path("Address").stringValue() == email } }
            .path("ID").stringValue()
        return mapper.readTree(get(mailpit.getMappedPort(8025), "/api/v1/message/$id").body()).path("Text").stringValue()
    }

    private fun verifyMailboxActions(password: String) {
        val email = "cross-${UUID.randomUUID()}@example.ru"
        val changed = "new-$email"
        val newPassword = "Replacement-$password"
        fun proof(path: String, purpose: String, recipient: String, count: Int, jwt: String? = null): Map<String, String> {
            val body = mutableMapOf("email" to recipient, "locale" to "en")
            if (jwt != null) body["currentPassword"] = newPassword
            val start = post(identityPort, "$path/start", body, jwt)
            assertThat(start.statusCode()).isEqualTo(202)
            awaitMailCount(count)
            val text = latestMessage(recipient)
            val id = mapper.readTree(start.body()).path("challengeId").stringValue()
            val code = requireNotNull(Regex("""code ([0-9]{6})\b""").find(text)).groupValues[1]
            assertThat(text).contains("Ritoma")
            if (purpose == "change") {
                assertThat(text).doesNotContain("https:", "#action=", id)
            } else {
                val link = text.lineSequence().single { it.contains("#action=") }
                assertThat(link.trim()).isEqualTo("https://cookie.invalid/verify-email#action=$purpose&challengeId=$id&code=$code")
            }
            return mapOf("challengeId" to id, "code" to code)
        }
        val signup = "/v1/auth/email/signup"
        val create = proof(signup, "signup", email, 5) + ("newPassword" to password)
        assertThat(post(identityPort, "$signup/complete", create).statusCode()).isEqualTo(204)
        val reset = "/v1/auth/password/reset"
        val resetBody = proof(reset, "reset", email, 6) + ("newPassword" to newPassword)
        assertThat(post(identityPort, "$reset/complete", resetBody).statusCode()).isEqualTo(204)
        awaitMailCount(7)
        assertThat(latestMessage(email)).contains("Пароль Ritoma изменён", "Your Ritoma password changed")
        val login = post(identityPort, "/v1/auth/email/login", mapOf("email" to email, "password" to newPassword))
        assertThat(login.statusCode()).isEqualTo(200)
        val jwt = mapper.readTree(login.body()).path("accessToken").stringValue()
        awaitMailCount(8)
        val change = "/v1/auth/email/change"
        val update = proof(change, "change", changed, 9, jwt)
        assertThat(post(identityPort, "$change/complete", update, jwt).statusCode()).isEqualTo(204)
        awaitMailCount(10)
        assertThat(latestMessage(email)).contains("Адрес для входа в Ritoma изменён", "Your Ritoma email changed")
            .doesNotContain("https:", update.getValue("code"), changed)
    }

    private fun patchSettings(jwt: String, version: Long, body: String, key: UUID = UUID.randomUUID()) =
        request(notificationPort, "PATCH", "/v1/notifications/settings", body, jwt,
            mapOf("Idempotency-Key" to key.toString(), "If-Match-Version" to version.toString()))

    private fun checkSettingsReplay(jwt: String) {
        val key = UUID.randomUUID()
        val on = """{"goalWarning":{"enabled":true}}"""
        val off = """{"goalWarning":{"enabled":false}}"""
        assertThat(patchSettings(jwt, 1, on, key).statusCode()).isEqualTo(200)
        val disabled = patchSettings(jwt, 2, off)
        assertThat(disabled.statusCode()).isEqualTo(200)
        val replay = patchSettings(jwt, 1, on, key)
        assertThat(replay.statusCode()).isEqualTo(200)
        val current = mapper.readTree(get(notificationPort, "/v1/notifications/settings", jwt).body())
        assertThat(current.path("goalWarning").path("enabled").booleanValue()).isFalse()
        assertThat(current.path("version").longValue()).isEqualTo(3)
        assertThat(mapper.readTree(replay.body())).isEqualTo(current)
        assertThat(mapper.readTree(disabled.body())).isEqualTo(current)
        for (conflict in listOf(patchSettings(jwt, 2, on), patchSettings(jwt, 3, on, key), patchSettings(jwt, 1, off, key))) {
            assertThat(conflict.statusCode()).isEqualTo(409)
            assertThat(conflict.headers().firstValue("Cache-Control").orElse("")).contains("no-store")
            assertThat(mapper.readTree(conflict.body())).isEqualTo(current)
        }
        val headers = mapOf("Idempotency-Key" to UUID.randomUUID().toString(), "If-Match-Version" to "3")
        for (invalid in listOf(emptyMap(), headers - "Idempotency-Key", headers - "If-Match-Version",
            headers + ("If-Match-Version" to "0"), headers + ("Idempotency-Key" to "1-1-1-1-1"),
            headers + ("if-match-version" to "3"), headers + ("idempotency-key" to key.toString()))) {
            assertThat(request(notificationPort, "PATCH", "/v1/notifications/settings", on, jwt, invalid).statusCode())
                .describedAs("Invalid settings headers %s", invalid.keys).isEqualTo(400)
        }
        assertThat(mapper.readTree(get(notificationPort, "/v1/notifications/settings", jwt).body())).isEqualTo(current)
    }

    private fun checkDeviceRemoval(owner: String, other: String) {
        val devices = "/v1/notifications/devices"
        val registrations = "/v1/notifications/device-registrations"
        val input = mapOf("platform" to "IOS", "token" to "synthetic-device-token")
        fun register(id: String) = post(notificationPort, devices, input + ("deviceId" to id), owner)
        fun delete(path: String, token: String?) = request(notificationPort, "DELETE", path, "", token).statusCode()

        assertThat(register("mobile/02").statusCode()).isEqualTo(400)
        assertThat(notificationCount("push_devices")).isZero()
        val id = "ios:Phone_1-A.~+".padEnd(255, 'x')
        assertThat(register(id).statusCode()).isEqualTo(201)
        assertThat(delete("$devices/$id", owner)).isEqualTo(204)

        // Simulate a pre-upgrade registration whose client ID cannot fit in a path segment.
        val created = register("legacy")
        assertThat(created.statusCode()).isEqualTo(201)
        val registrationId = UUID.fromString(mapper.readTree(created.body()).path("id").stringValue())
        notificationSql("UPDATE push_devices SET device_id='mobile/02' WHERE id='$registrationId'")
        val path = "$registrations/$registrationId"
        assertThat(delete(path, null)).isEqualTo(401)
        assertThat(delete("$registrations/invalid", owner)).isEqualTo(400)
        assertThat(delete("$registrations/1-2-3-4-5", owner)).isEqualTo(400)
        assertThat(delete(path, other)).isEqualTo(404)
        assertThat(notificationCount("push_devices")).isOne()
        assertThat(delete(path, owner)).isEqualTo(204)
        assertThat(delete(path, owner)).isEqualTo(404)
        assertThat(notificationCount("push_devices")).isZero()
    }

    private fun registerAnotherAccount(password: String): String {
        val attempt = UUID.randomUUID()
        val email = "isolation-${attempt.toString().take(8)}@example.ru"
        val proof = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
        assertThat(post(identityPort, "/v1/auth/email/register", mapOf("registrationAttemptId" to attempt,
            "email" to email, "password" to password, "registrationProof" to proof)).statusCode()).isEqualTo(202)
        awaitMailCount(3)
        val messages = mapper.readTree(get(mailpit.getMappedPort(8025), "/api/v1/messages").body()).path("messages")
        val id = messages.first { message -> message.path("To").any { it.path("Address").stringValue() == email } }.path("ID").stringValue()
        val text = mapper.readTree(get(mailpit.getMappedPort(8025), "/api/v1/message/$id").body()).path("Text").stringValue()
        val token = URLDecoder.decode(text.lineSequence().first { it.contains("#token=") }.substringAfter("#token="), StandardCharsets.UTF_8)
        assertThat(post(identityPort, "/v1/auth/email/verification/confirm", mapOf("token" to token, "registrationProof" to proof)).statusCode())
            .isEqualTo(204)
        val login = post(identityPort, "/v1/auth/email/login", mapOf("email" to email, "password" to password, "deviceId" to "second-device"))
        assertThat(login.statusCode()).isEqualTo(200)
        return mapper.readTree(login.body()).path("accessToken").stringValue()
    }

    private fun mailCount(): Int = mapper.readTree(get(mailpit.getMappedPort(8025), "/api/v1/messages").body()).path("total").intValue()

    private fun awaitMailCount(expected: Int) {
        await().atMost(Duration.ofSeconds(30)).untilAsserted {
            assertThat(mailCount()).withFailMessage("Expected %s messages; delivery states: %s", expected, deliveryStates())
                .isEqualTo(expected)
        }
    }

    private fun deliveryStates(): List<String> =
        DriverManager.getConnection(postgres.jdbcUrl.replace("/identity", "/notification"), postgres.username, postgres.password).use { db ->
            db.createStatement().use { statement ->
                statement.executeQuery("SELECT status, last_code FROM delivery_jobs ORDER BY created_at").use { rows ->
                    buildList { while (rows.next()) add("${rows.getString(1)}:${rows.getString(2)}") }
                }
            }
        }

    private fun notificationSql(sql: String) {
        DriverManager.getConnection(postgres.jdbcUrl.replace("/identity", "/notification"), postgres.username, postgres.password).use { db ->
            db.createStatement().use { it.execute(sql) }
        }
    }

    private fun notificationCount(table: String): Long =
        DriverManager.getConnection(postgres.jdbcUrl.replace("/identity", "/notification"), postgres.username, postgres.password).use { db ->
            db.createStatement().use { statement ->
                statement.executeQuery("SELECT count(*) FROM $table").use { rows -> check(rows.next()); rows.getLong(1) }
            }
        }

    companion object {
        class ServiceContainer(image: String) : GenericContainer<ServiceContainer>(image)
        @Container @JvmStatic val postgres = PostgreSQLContainer("postgres:18.6-alpine3.24").withDatabaseName("identity")
        @Container @JvmStatic val nats = ServiceContainer("nats:2.14.6-alpine3.22").withCommand("-js").withExposedPorts(4222)
        @Container @JvmStatic val redis = ServiceContainer("redis:8.2-alpine").withExposedPorts(6379)
        @Container @JvmStatic val mailpit = ServiceContainer("axllent/mailpit:v1.31.0").withExposedPorts(1025, 8025)
        private val mapper = JsonMapper.builder().findAndAddModules().build()
        private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
        private val processes = mutableListOf<Process>()
        private val temporary = Files.createTempDirectory("cookie-notification-flow-")
        private var identityPort = 0
        private var notificationPort = 0

        @BeforeAll @JvmStatic fun startServices() {
            DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { db ->
                db.createStatement().use { it.execute("CREATE DATABASE notification") }
            }
            identityPort = freePort()
            val key = temporary.resolve("notification-private.jwk")
            val common = mapOf("SPRING_PROFILES_ACTIVE" to "test", "COOKIE_NATS_URL" to "nats://${nats.host}:${nats.getMappedPort(4222)}")
            start("identity", common + mapOf("PORT" to identityPort.toString(),
                "COOKIE_IDENTITY_DATABASE_URL" to postgres.jdbcUrl, "COOKIE_IDENTITY_DATABASE_USER" to postgres.username,
                "COOKIE_IDENTITY_DATABASE_PASSWORD" to postgres.password,
                "COOKIE_DEV_NOTIFICATION_PRIVATE_KEY_OUTPUT_PATH" to key.toString(),
                "COOKIE_IDENTITY_DELETIONRECONCILIATIONDELAY" to "PT0.5S"))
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
        }

        private fun start(service: String, environment: Map<String, String>) {
            val jar = requireNotNull(System.getProperty("cookie.test.$service-jar"))
            val process = ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx384m", "-jar", jar).apply {
                environment().putAll(environment)
                redirectErrorStream(true)
                redirectOutput(temporary.resolve("$service.log").toFile())
            }.start()
            processes += process
        }

        private fun awaitService(port: Int) {
            await().atMost(Duration.ofSeconds(75)).pollInterval(Duration.ofMillis(250)).until {
                check(processes.all { it.isAlive }) { "A service exited; inspect synthetic-test logs at $temporary" }
                runCatching { get(port, "/readyz").statusCode() == 200 }.getOrDefault(false)
            }
        }

        @AfterAll @JvmStatic fun stopServices() {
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
