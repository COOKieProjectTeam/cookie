package com.cookie.identity

import com.cookie.identity.generated.model.AccountDeletionRequest
import com.cookie.identity.generated.model.EmailLoginRequest
import com.cookie.identity.generated.model.EmailRegistrationRequest
import com.cookie.identity.generated.model.EmailVerificationConfirmRequest
import com.cookie.identity.generated.model.RefreshTokenRequest
import com.cookie.identity.security.totp
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.JWEAlgorithm
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.crypto.RSADecrypter
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.SignedJWT
import io.nats.client.Nats
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.bouncycastle.util.encoders.Base32
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.core.env.Environment
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Tag("integration")
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IdentityFlowIntegrationTest {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var jdbc: JdbcTemplate

    @Autowired
    private lateinit var objectMapper: ObjectMapper

    @Autowired
    private lateinit var dataSource: DataSource

    @BeforeEach
    fun resetSharedRateLimits() {
        jdbc.update("TRUNCATE TABLE rate_limit_buckets")
    }

    @Test
    fun `register confirm idempotent refresh token reuse and encrypted outbox are atomic`() {
        val unique = UUID.randomUUID().toString().take(8)
        val email = "identity-$unique@пример.рф"
        val password = "НадежныйПароль-$unique"
        val registrationProof = registrationProof()
        val registrationAttemptId = UUID.randomUUID()
        val requestId = UUID.randomUUID()

        val register = post(
            "/v1/auth/email/register",
            EmailRegistrationRequest(registrationAttemptId, email, password, registrationProof, "ru-RU"),
            mapOf("X-Request-Id" to requestId.toString()),
        )
        assertThat(register.statusCode()).isEqualTo(HttpStatus.ACCEPTED.value())
        assertThat(register.headers().firstValue("X-Request-Id").orElseThrow()).isEqualTo(requestId.toString())
        val canonicalEmail = "identity-$unique@xn--e1afmkfd.xn--p1ai"
        val persistedAttemptId = requireNotNull(
            jdbc.queryForObject(
                """
                SELECT aggregate_id::uuid FROM outbox_events
                WHERE event_type = 'notification.email.requested' AND correlation_id = ?
                """.trimIndent(),
                UUID::class.java,
                requestId,
            ),
        )
        assertThat(persistedAttemptId).isEqualTo(registrationAttemptId)
        assertThat(
            jdbc.queryForObject(
                """
                SELECT correlation_id FROM outbox_events
                WHERE event_type = 'notification.email.requested' AND aggregate_id = ?
                """.trimIndent(),
                UUID::class.java,
                persistedAttemptId.toString(),
            ),
        ).isEqualTo(requestId)

        val payloadJson = requireNotNull(
            jdbc.queryForObject(
                """
                SELECT payload::text FROM outbox_events
                WHERE event_type = 'notification.email.requested' AND aggregate_id = ?
                ORDER BY occurred_at DESC LIMIT 1
                """.trimIndent(),
                String::class.java,
                persistedAttemptId.toString(),
            ),
        )
        assertThat(payloadJson).doesNotContain(email, password)
        val compactJwe = objectMapper.readTree(payloadJson).path("encryptedPayload").stringValue()
        val jwe = JWEObject.parse(compactJwe).apply { decrypt(RSADecrypter(notificationPrivateKey)) }
        val delivery = objectMapper.readTree(jwe.payload.toString())
        assertThat(delivery.path("registrationAttemptId").stringValue())
            .isEqualTo(registrationAttemptId.toString())
        assertThat(delivery.path("recipientEmail").stringValue()).isEqualTo(canonicalEmail)
        assertThat(delivery.path("locale").stringValue()).isEqualTo("ru-RU")
        val verificationToken = delivery.path("token").stringValue()
        val tokenParts = verificationToken.split('.', limit = 4)
        assertThat(UUID.fromString(tokenParts[1])).isEqualTo(registrationAttemptId)
        val verificationTokenId = UUID.fromString(tokenParts[2])
        assertThat(
            jdbc.queryForObject(
                "SELECT verifier_hash FROM registration_verification_tokens WHERE id = ?",
                String::class.java,
                verificationTokenId,
            ),
        ).hasSize(64).doesNotContain(verificationToken)

        val malformedProof = post(
            "/v1/auth/email/verification/confirm",
            EmailVerificationConfirmRequest(verificationToken, "malformed"),
        )
        assertThat(malformedProof.statusCode()).isEqualTo(HttpStatus.BAD_REQUEST.value())
        assertThat(objectMapper.readTree(malformedProof.body()).path("code").stringValue())
            .isEqualTo("INVALID_VERIFICATION_TOKEN")

        val confirm = post(
            "/v1/auth/email/verification/confirm",
            EmailVerificationConfirmRequest(verificationToken, registrationProof),
        )
        assertThat(confirm.statusCode()).isEqualTo(HttpStatus.NO_CONTENT.value())
        assertThat(confirm.body()).isEmpty()
        val accountId = requireNotNull(
            jdbc.queryForObject(
                "SELECT account_id FROM email_credentials WHERE email = ?",
                UUID::class.java,
                canonicalEmail,
            ),
        )
        assertThat(
            jdbc.queryForObject(
                """
                SELECT completed_at IS NOT NULL
                    AND activated_account_id = ?
                    AND pending_password_hash IS NULL
                FROM registration_attempts WHERE id = ?
                """.trimIndent(),
                Boolean::class.java,
                accountId,
                registrationAttemptId,
            ),
        ).isTrue()
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE event_type = 'account.activated' AND aggregate_id = ?",
                Int::class.java,
                accountId.toString(),
            ),
        ).isEqualTo(1)

        val confirmAgain = post(
            "/v1/auth/email/verification/confirm",
            EmailVerificationConfirmRequest(verificationToken, registrationProof),
        )
        assertThat(confirmAgain.statusCode()).isEqualTo(HttpStatus.NO_CONTENT.value())

        val completedPayloadConflict = post(
            "/v1/auth/email/register",
            EmailRegistrationRequest(
                registrationAttemptId,
                email,
                "$password-changed",
                registrationProof,
                "ru-RU",
            ),
        )
        assertThat(completedPayloadConflict.statusCode()).isEqualTo(HttpStatus.CONFLICT.value())

        val login = post(
            "/v1/auth/email/login",
            EmailLoginRequest(email, password, "integration-device"),
        )
        assertThat(login.statusCode()).isEqualTo(HttpStatus.OK.value())
        assertTokenResponseIsNotCacheable(login)
        val loginBody = objectMapper.readTree(login.body())
        val firstRefresh = loginBody.path("refreshToken").stringValue()
        assertThat(loginBody.path("user").path("id").stringValue()).isEqualTo(accountId.toString())
        assertAccessTokenVerifies(loginBody.path("accessToken").stringValue(), accountId)

        val retryKey = UUID.randomUUID().toString()
        val concurrentRefreshes = simultaneously(
            listOf(
                {
                    post(
                        "/v1/auth/refresh",
                        RefreshTokenRequest(firstRefresh),
                        mapOf("Idempotency-Key" to retryKey),
                    )
                },
                {
                    post(
                        "/v1/auth/refresh",
                        RefreshTokenRequest(firstRefresh),
                        mapOf("Idempotency-Key" to retryKey),
                    )
                },
            ),
        )
        assertThat(concurrentRefreshes.map { it.statusCode() })
            .containsOnly(HttpStatus.OK.value())
        concurrentRefreshes.forEach(::assertTokenResponseIsNotCacheable)
        val replacementRefreshes = concurrentRefreshes.map {
            objectMapper.readTree(it.body()).path("refreshToken").stringValue()
        }
        assertThat(replacementRefreshes).containsOnly(replacementRefreshes.first())

        val rotateAgain = post(
            "/v1/auth/refresh",
            RefreshTokenRequest(replacementRefreshes.first()),
            mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
        )
        assertThat(rotateAgain.statusCode()).isEqualTo(HttpStatus.OK.value())
        val currentRefresh = objectMapper.readTree(rotateAgain.body()).path("refreshToken").stringValue()

        val staleExactRetry = post(
            "/v1/auth/refresh",
            RefreshTokenRequest(firstRefresh),
            mapOf("Idempotency-Key" to retryKey),
        )
        assertThat(staleExactRetry.statusCode()).isEqualTo(HttpStatus.UNAUTHORIZED.value())

        val rotateAfterStaleRetry = post(
            "/v1/auth/refresh",
            RefreshTokenRequest(currentRefresh),
            mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
        )
        assertThat(rotateAfterStaleRetry.statusCode()).isEqualTo(HttpStatus.OK.value())
        val latestRefresh = objectMapper.readTree(rotateAfterStaleRetry.body()).path("refreshToken").stringValue()

        val reusedCredentialWithAnotherKey = post(
            "/v1/auth/refresh",
            RefreshTokenRequest(firstRefresh),
            mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
        )
        assertThat(reusedCredentialWithAnotherKey.statusCode()).isEqualTo(HttpStatus.UNAUTHORIZED.value())

        val familyRevoked = post(
            "/v1/auth/refresh",
            RefreshTokenRequest(latestRefresh),
            mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
        )
        assertThat(familyRevoked.statusCode()).isEqualTo(HttpStatus.UNAUTHORIZED.value())

        await().atMost(Duration.ofSeconds(10)).untilAsserted {
            assertThat(
                jdbc.queryForObject(
                    """
                    SELECT count(*) FROM outbox_events
                    WHERE (
                        (aggregate_id = ? AND event_type = 'notification.email.requested')
                        OR (aggregate_id = ? AND event_type = 'account.activated')
                    )
                      AND published_at IS NOT NULL
                    """.trimIndent(),
                    Int::class.java,
                    persistedAttemptId.toString(),
                    accountId.toString(),
                ),
            ).isEqualTo(2)
        }
        assertPublishedEnvelope(persistedAttemptId, "notification.email.requested")
        assertPublishedEnvelope(accountId, "account.activated")
    }

    @Test
    fun `simultaneously started duplicate registration and confirmation commit each transition once`() {
        val unique = UUID.randomUUID().toString().take(8)
        val email = "concurrent-$unique@example.ru"
        val password = "ValidPassword-$unique"
        val registrationProof = registrationProof()
        val registrationAttemptId = UUID.randomUUID()
        val registration = {
            post(
                "/v1/auth/email/register",
                EmailRegistrationRequest(registrationAttemptId, email, password, registrationProof, "ru-RU"),
            )
        }

        assertThat(simultaneously(listOf(registration, registration)).map { it.statusCode() })
            .containsOnly(HttpStatus.ACCEPTED.value())
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM email_credentials WHERE email = ?",
                Int::class.java,
                email,
            ),
        ).isZero()
        val persistedAttemptId = requireNotNull(
            jdbc.queryForObject(
                "SELECT id FROM registration_attempts WHERE email = ?",
                UUID::class.java,
                email,
            ),
        )
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM registration_attempts WHERE email = ?",
                Int::class.java,
                email,
            ),
        ).isEqualTo(1)
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'notification.email.requested'",
                Int::class.java,
                persistedAttemptId.toString(),
            ),
        ).isEqualTo(1)

        val token = latestVerificationToken(email)
        val confirmation = {
            post(
                "/v1/auth/email/verification/confirm",
                EmailVerificationConfirmRequest(token, registrationProof),
            )
        }
        assertThat(simultaneously(listOf(confirmation, confirmation)).map { it.statusCode() })
            .containsOnly(HttpStatus.NO_CONTENT.value())
        val accountId = requireNotNull(
            jdbc.queryForObject(
                "SELECT account_id FROM email_credentials WHERE email = ?",
                UUID::class.java,
                email,
            ),
        )
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'account.activated'",
                Int::class.java,
                accountId.toString(),
            ),
        ).isEqualTo(1)
    }

    @Test
    fun `persisted exact registration retries bypass email limit and proof reuse conflicts globally`() {
        val unique = UUID.randomUUID().toString().take(8)
        val email = "retry-$unique@example.ru"
        val password = "ValidPassword-$unique"
        val proof = registrationProof()
        val attemptId = UUID.randomUUID()
        val request = EmailRegistrationRequest(attemptId, email, password, proof, "ru-RU")

        repeat(6) {
            assertThat(post("/v1/auth/email/register", request).statusCode())
                .isEqualTo(HttpStatus.ACCEPTED.value())
        }
        assertThat(
            jdbc.queryForObject(
                "SELECT attempt_count FROM rate_limit_buckets WHERE scope_key LIKE 'register:email:%'",
                Int::class.java,
            ),
        ).isEqualTo(1)
        assertThat(
            jdbc.queryForObject(
                "SELECT attempt_count FROM rate_limit_buckets WHERE scope_key LIKE 'register:ip:%'",
                Int::class.java,
            ),
        ).isEqualTo(6)

        val conflict = post(
            "/v1/auth/email/register",
            EmailRegistrationRequest(attemptId, email, "$password-changed", proof, "ru-RU"),
        )
        assertThat(conflict.statusCode()).isEqualTo(HttpStatus.CONFLICT.value())
        assertThat(objectMapper.readTree(conflict.body()).path("code").stringValue())
            .isEqualTo("REGISTRATION_ATTEMPT_CONFLICT")
        val proofReuseAcrossEmail = post(
            "/v1/auth/email/register",
            EmailRegistrationRequest(
                UUID.randomUUID(),
                "other-$unique@example.ru",
                password,
                proof,
                "ru-RU",
            ),
        )
        assertThat(proofReuseAcrossEmail.statusCode()).isEqualTo(HttpStatus.CONFLICT.value())
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM registration_attempts WHERE id = ?",
                Int::class.java,
                attemptId,
            ),
        ).isEqualTo(1)
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'notification.email.requested'",
                Int::class.java,
                attemptId.toString(),
            ),
        ).isEqualTo(1)
    }

    @Test
    fun `registration retry responses and limits do not reveal an existing account`() {
        listOf(false, true).forEach { accountExists ->
            val unique = UUID.randomUUID().toString().take(8)
            val email = "private-retry-$unique@example.ru"
            val password = "ValidPassword-$unique"
            if (accountExists) registerAndConfirm(email, password)
            jdbc.update("TRUNCATE TABLE rate_limit_buckets")
            val attemptId = UUID.randomUUID()
            val proof = registrationProof()
            val request = EmailRegistrationRequest(attemptId, email, password, proof, "ru-RU")

            repeat(6) {
                assertThat(post("/v1/auth/email/register", request).statusCode()).isEqualTo(202)
            }
            assertThat(jdbc.queryForObject(
                "SELECT attempt_count FROM rate_limit_buckets WHERE scope_key LIKE 'register:email:%'",
                Int::class.java,
            )).isEqualTo(1)
            assertThat(jdbc.queryForObject(
                "SELECT attempt_count FROM rate_limit_buckets WHERE scope_key LIKE 'register:ip:%'",
                Int::class.java,
            )).isEqualTo(6)
            listOf(
                EmailRegistrationRequest(attemptId, email, "$password-changed", proof, "ru-RU"),
                EmailRegistrationRequest(attemptId, email, password, proof, "en-US"),
                EmailRegistrationRequest(UUID.randomUUID(), "other-$email", password, proof, "ru-RU"),
            ).forEach { changed ->
                val response = post("/v1/auth/email/register", changed)
                assertThat(response.statusCode()).isEqualTo(409)
                assertThat(objectMapper.readTree(response.body()).path("code").stringValue())
                    .isEqualTo("REGISTRATION_ATTEMPT_CONFLICT")
            }
            assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM registration_attempts WHERE id = ?", Int::class.java, attemptId,
            )).isEqualTo(1)
            assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'notification.email.requested'",
                Int::class.java, attemptId.toString(),
            )).isEqualTo(if (accountExists) 0 else 1)
            if (accountExists) {
                assertThat(jdbc.queryForObject(
                    """SELECT abandoned_at IS NOT NULL AND pending_password_hash IS NULL AND locale IS NULL
                        AND completed_at IS NULL AND activated_account_id IS NULL
                        FROM registration_attempts WHERE id = ?""",
                    Boolean::class.java, attemptId,
                )).isTrue()
            }
        }
    }

    @Test
    fun `resend cooldown and throttling do not distinguish pending suppressed or losing attempts`() {
        listOf("pending", "suppressed", "losing").forEach { state ->
            val unique = UUID.randomUUID().toString().take(8)
            val email = "private-resend-$unique@example.ru"
            val password = "ValidPassword-$unique"
            if (state == "suppressed") registerAndConfirm(email, password)
            val attemptId = UUID.randomUUID()
            val proof = registrationProof()
            assertThat(post(
                "/v1/auth/email/register",
                EmailRegistrationRequest(attemptId, email, password, proof, "ru-RU"),
            ).statusCode()).isEqualTo(202)
            val losingToken = if (state == "losing") latestVerificationToken(attemptId) else null
            if (state == "losing") registerAndConfirm(email, password)
            jdbc.update("TRUNCATE TABLE rate_limit_buckets")
            val request = mapOf(
                "registrationAttemptId" to attemptId.toString(), "email" to email, "registrationProof" to proof,
            )

            assertThat(post("/v1/auth/email/verification/resend", request).statusCode()).isEqualTo(202)
            assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM rate_limit_buckets WHERE scope_key LIKE 'resend:email-%'", Int::class.java,
            )).isZero()
            jdbc.update(
                "UPDATE registration_attempts SET created_at = created_at - interval '2 minutes' WHERE id = ?",
                attemptId,
            )
            jdbc.update(
                "UPDATE registration_verification_tokens SET issued_at = issued_at - interval '2 minutes' WHERE attempt_id = ?",
                attemptId,
            )
            repeat(2) {
                assertThat(post("/v1/auth/email/verification/resend", request).statusCode()).isEqualTo(202)
            }
            assertThat(jdbc.queryForObject(
                "SELECT attempt_count FROM rate_limit_buckets WHERE scope_key LIKE 'resend:email-minute:%'",
                Int::class.java,
            )).isEqualTo(1)
            assertThat(jdbc.queryForObject(
                "SELECT attempt_count FROM rate_limit_buckets WHERE scope_key LIKE 'resend:email-hour:%'",
                Int::class.java,
            )).isEqualTo(1)
            assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM registration_verification_tokens WHERE attempt_id = ?", Int::class.java, attemptId,
            )).isEqualTo(2)
            jdbc.update(
                "UPDATE registration_attempts SET created_at = created_at - interval '2 minutes' WHERE id = ?",
                attemptId,
            )
            jdbc.update(
                "UPDATE registration_verification_tokens SET issued_at = issued_at - interval '2 minutes' WHERE attempt_id = ?",
                attemptId,
            )
            assertThat(post("/v1/auth/email/verification/resend", request).statusCode()).isEqualTo(429)
            assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'notification.email.requested'",
                Int::class.java, attemptId.toString(),
            )).isEqualTo(when (state) { "pending" -> 2; "losing" -> 1; else -> 0 })
            if (losingToken != null) {
                assertThat(post(
                    "/v1/auth/email/verification/confirm", EmailVerificationConfirmRequest(losingToken, proof),
                ).statusCode()).isEqualTo(400)
            }
            if (state != "pending") {
                assertThat(jdbc.queryForObject(
                    "SELECT abandoned_at IS NOT NULL AND pending_password_hash IS NULL AND locale IS NULL FROM registration_attempts WHERE id = ?",
                    Boolean::class.java, attemptId,
                )).isTrue()
            }
        }
    }

    @Test
    fun `simultaneously started competing confirmations produce one winner and one scrubbed tombstone`() {
        val unique = UUID.randomUUID().toString().take(8)
        val email = "winner-$unique@example.ru"
        val firstPassword = "FirstPassword-$unique"
        val secondPassword = "SecondPassword-$unique"
        val firstProof = registrationProof()
        val secondProof = registrationProof()
        val firstAttemptId = UUID.randomUUID()
        val secondAttemptId = UUID.randomUUID()

        assertThat(
            post(
                "/v1/auth/email/register",
                EmailRegistrationRequest(firstAttemptId, email, firstPassword, firstProof, null),
            ).statusCode(),
        ).isEqualTo(HttpStatus.ACCEPTED.value())
        assertThat(
            post(
                "/v1/auth/email/register",
                EmailRegistrationRequest(secondAttemptId, email, secondPassword, secondProof, null),
            ).statusCode(),
        ).isEqualTo(HttpStatus.ACCEPTED.value())
        val firstToken = latestVerificationToken(firstAttemptId)
        val secondToken = latestVerificationToken(secondAttemptId)

        val results = simultaneously(
            listOf(
                {
                    post(
                        "/v1/auth/email/verification/confirm",
                        EmailVerificationConfirmRequest(firstToken, firstProof),
                    )
                },
                {
                    post(
                        "/v1/auth/email/verification/confirm",
                        EmailVerificationConfirmRequest(secondToken, secondProof),
                    )
                },
            ),
        )

        assertThat(results.map { it.statusCode() })
            .containsExactlyInAnyOrder(HttpStatus.NO_CONTENT.value(), HttpStatus.BAD_REQUEST.value())
        val firstWon = results.first().statusCode() == HttpStatus.NO_CONTENT.value()
        val winningAttemptId = if (firstWon) firstAttemptId else secondAttemptId
        val losingAttemptId = if (firstWon) secondAttemptId else firstAttemptId
        val winningPassword = if (firstWon) firstPassword else secondPassword
        val losingPassword = if (firstWon) secondPassword else firstPassword
        val losingProof = if (firstWon) secondProof else firstProof
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM registration_attempts WHERE id = ? AND completed_at IS NOT NULL",
                Int::class.java,
                winningAttemptId,
            ),
        ).isEqualTo(1)
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM registration_attempts WHERE id = ?",
                Int::class.java,
                losingAttemptId,
            ),
        ).isEqualTo(1)
        assertThat(
            jdbc.queryForObject(
                """
                SELECT abandoned_at IS NOT NULL
                    AND pending_password_hash IS NULL
                    AND locale IS NULL
                FROM registration_attempts WHERE id = ?
                """.trimIndent(),
                Boolean::class.java,
                losingAttemptId,
            ),
        ).isTrue()
        assertThat(
            post(
                "/v1/auth/email/register",
                EmailRegistrationRequest(losingAttemptId, email, losingPassword, losingProof, null),
            ).statusCode(),
        ).isEqualTo(HttpStatus.ACCEPTED.value())
        assertThat(
            post(
                "/v1/auth/email/register",
                EmailRegistrationRequest(losingAttemptId, email, "$losingPassword-changed", losingProof, null),
            ).statusCode(),
        ).isEqualTo(HttpStatus.CONFLICT.value())
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM email_credentials WHERE email = ?",
                Int::class.java,
                email,
            ),
        ).isEqualTo(1)
        assertThat(post("/v1/auth/email/login", EmailLoginRequest(email, losingPassword, null)).statusCode())
            .isEqualTo(HttpStatus.UNAUTHORIZED.value())
        assertThat(post("/v1/auth/email/login", EmailLoginRequest(email, winningPassword, null)).statusCode())
            .isEqualTo(HttpStatus.OK.value())
    }

    @Test
    fun `registration lock contention fails within the configured database deadline`() {
        val email = "lock-${UUID.randomUUID().toString().take(8)}@example.ru"
        val registrationAttemptId = UUID.randomUUID()
        lateinit var response: HttpResponse<String>
        lateinit var elapsed: Duration

        dataSource.connection.use { blocker ->
            blocker.autoCommit = false
            blocker.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))").use { statement ->
                statement.setString(1, "identity:registration:$email")
                statement.execute()
            }
            val startedAt = System.nanoTime()
            response = post(
                "/v1/auth/email/register",
                EmailRegistrationRequest(
                    registrationAttemptId,
                    email,
                    "Valid password for lock test",
                    registrationProof(),
                    null,
                ),
            )
            elapsed = Duration.ofNanos(System.nanoTime() - startedAt)
            blocker.rollback()
        }

        assertThat(response.statusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE.value())
        assertThat(response.headers().firstValue("Retry-After").orElseThrow()).isEqualTo("1")
        assertThat(elapsed).isLessThan(Duration.ofSeconds(5))
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM registration_attempts WHERE email = ?",
                Int::class.java,
                email,
            ),
        ).isZero()
    }

    @Test
    fun `email token cannot activate an attacker password without its client proof`() {
        val unique = UUID.randomUUID().toString().take(8)
        val email = "takeover-$unique@example.ru"
        val attackerPassword = "AttackerPassword-$unique"
        val ownerPassword = "OwnerPassword-Strong-$unique"
        val attackerProof = registrationProof()
        val ownerProof = registrationProof()
        val attackerAttemptId = UUID.randomUUID()
        val ownerAttemptId = UUID.randomUUID()

        assertThat(
            post(
                "/v1/auth/email/register",
                EmailRegistrationRequest(attackerAttemptId, email, attackerPassword, attackerProof, null),
            ).statusCode(),
        ).isEqualTo(HttpStatus.ACCEPTED.value())
        val attackerChallenge = latestVerificationToken(attackerAttemptId)

        assertThat(
            post(
                "/v1/auth/email/register",
                EmailRegistrationRequest(ownerAttemptId, email, ownerPassword, ownerProof, null),
            ).statusCode(),
        ).isEqualTo(HttpStatus.ACCEPTED.value())
        val ownerChallenge = latestVerificationToken(ownerAttemptId)

        assertThat(ownerChallenge).isNotEqualTo(attackerChallenge)
        assertThat(
            post(
                "/v1/auth/email/verification/confirm",
                EmailVerificationConfirmRequest(attackerChallenge, ownerProof),
            ).statusCode(),
        ).isEqualTo(HttpStatus.BAD_REQUEST.value())
        assertThat(
            post(
                "/v1/auth/email/verification/confirm",
                EmailVerificationConfirmRequest(ownerChallenge, ownerProof),
            ).statusCode(),
        ).isEqualTo(HttpStatus.NO_CONTENT.value())
        assertThat(
            post(
                "/v1/auth/email/verification/confirm",
                EmailVerificationConfirmRequest(attackerChallenge, attackerProof),
            ).statusCode(),
        ).isEqualTo(HttpStatus.BAD_REQUEST.value())

        assertThat(
            post("/v1/auth/email/login", EmailLoginRequest(email, attackerPassword, null)).statusCode(),
        ).isEqualTo(HttpStatus.UNAUTHORIZED.value())
        assertThat(
            post("/v1/auth/email/login", EmailLoginRequest(email, ownerPassword, null)).statusCode(),
        ).isEqualTo(HttpStatus.OK.value())
    }

    @Test
    fun `refresh recovery bypasses a saturated family bucket but verified reuse still revokes`() {
        val unique = UUID.randomUUID().toString().take(8)
        val email = "recovery-$unique@example.ru"
        val password = "ValidPassword-$unique"
        registerAndConfirm(email, password)
        val login = post("/v1/auth/email/login", EmailLoginRequest(email, password, "recovery-device"))
        val predecessor = objectMapper.readTree(login.body()).path("refreshToken").stringValue()
        val predecessorId = UUID.fromString(predecessor.split('.', limit = 3)[1])
        val familyId = requireNotNull(
            jdbc.queryForObject(
                "SELECT family_id FROM refresh_credentials WHERE id = ?",
                UUID::class.java,
                predecessorId,
            ),
        )
        val idempotencyKey = UUID.randomUUID().toString()

        val rotation = post(
            "/v1/auth/refresh",
            RefreshTokenRequest(predecessor),
            mapOf("Idempotency-Key" to idempotencyKey),
        )
        assertThat(rotation.statusCode()).isEqualTo(HttpStatus.OK.value())
        val successor = objectMapper.readTree(rotation.body()).path("refreshToken").stringValue()
        assertThat(
            jdbc.queryForObject(
                """
                SELECT c.retry_until = f.expires_at
                FROM refresh_credentials c
                JOIN refresh_families f ON f.id = c.family_id
                WHERE c.id = ?
                """.trimIndent(),
                Boolean::class.java,
                predecessorId,
            ),
        ).isTrue()

        assertThat(
            jdbc.update(
                """
                UPDATE rate_limit_buckets
                SET attempt_count = 30,
                    expires_at = statement_timestamp() + interval '1 minute'
                WHERE scope_key LIKE 'refresh:family:%'
                """.trimIndent(),
            ),
        ).isEqualTo(1)

        val throttledRotation = post(
            "/v1/auth/refresh",
            RefreshTokenRequest(successor),
            mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
        )
        assertThat(throttledRotation.statusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS.value())
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM refresh_credentials WHERE family_id = ?",
                Int::class.java,
                familyId,
            ),
        ).isEqualTo(2)

        val beforeRetry = jdbc.queryForObject("SELECT clock_timestamp()", java.sql.Timestamp::class.java)
        val recovered = post(
            "/v1/auth/refresh",
            RefreshTokenRequest(predecessor),
            mapOf("Idempotency-Key" to idempotencyKey),
        )
        assertThat(recovered.statusCode()).isEqualTo(HttpStatus.OK.value())
        assertThat(objectMapper.readTree(recovered.body()).path("refreshToken").stringValue())
            .isEqualTo(successor)
        assertThat(jdbc.queryForObject(
            "SELECT last_activity_at >= ? FROM refresh_families WHERE id = ?", Boolean::class.java, beforeRetry, familyId,
        )).isTrue()
        assertThat(jdbc.queryForObject(
            "SELECT count(*) FROM refresh_credentials WHERE family_id = ?", Int::class.java, familyId,
        )).isEqualTo(2)
        assertThat(
            jdbc.queryForObject(
                "SELECT attempt_count FROM rate_limit_buckets WHERE scope_key LIKE 'refresh:family:%'",
                Int::class.java,
            ),
        ).isEqualTo(30)

        val verifiedReuse = post(
            "/v1/auth/refresh",
            RefreshTokenRequest(predecessor),
            mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
        )
        assertThat(verifiedReuse.statusCode()).isEqualTo(HttpStatus.UNAUTHORIZED.value())
        assertThat(
            jdbc.queryForObject(
                "SELECT status || ':' || revoke_reason FROM refresh_families WHERE id = ?",
                String::class.java,
                familyId,
            ),
        ).isEqualTo("REVOKED:TOKEN_REUSE_DETECTED")
        assertThat(
            jdbc.queryForObject(
                "SELECT attempt_count FROM rate_limit_buckets WHERE scope_key LIKE 'refresh:family:%'",
                Int::class.java,
            ),
        ).isEqualTo(30)
        assertThat(
            post(
                "/v1/auth/refresh",
                RefreshTokenRequest(successor),
                mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
            ).statusCode(),
        ).isEqualTo(HttpStatus.UNAUTHORIZED.value())
    }

    @Test
    fun `simultaneously started refreshes with different keys leave the whole family revoked`() {
        val unique = UUID.randomUUID().toString().take(8)
        val email = "reuse-$unique@example.ru"
        val password = "ValidPassword-$unique"
        registerAndConfirm(email, password)
        val login = post("/v1/auth/email/login", EmailLoginRequest(email, password, "reuse-device"))
        val firstRefresh = objectMapper.readTree(login.body()).path("refreshToken").stringValue()
        val firstCredentialId = UUID.fromString(firstRefresh.split('.', limit = 3)[1])
        val familyId = requireNotNull(
            jdbc.queryForObject(
                "SELECT family_id FROM refresh_credentials WHERE id = ?",
                UUID::class.java,
                firstCredentialId,
            ),
        )

        val outcomes = simultaneously(
            listOf(
                {
                    post(
                        "/v1/auth/refresh",
                        RefreshTokenRequest(firstRefresh),
                        mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
                    )
                },
                {
                    post(
                        "/v1/auth/refresh",
                        RefreshTokenRequest(firstRefresh),
                        mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
                    )
                },
            ),
        )
        assertThat(outcomes.map { it.statusCode() })
            .containsExactlyInAnyOrder(HttpStatus.OK.value(), HttpStatus.UNAUTHORIZED.value())
        val issuedSuccessor = objectMapper.readTree(outcomes.single { it.statusCode() == HttpStatus.OK.value() }.body())
            .path("refreshToken")
            .stringValue()
        assertThat(
            jdbc.queryForObject(
                """
                SELECT count(*) FROM refresh_families
                WHERE id = ?
                  AND status = 'REVOKED'
                  AND revoke_reason = 'TOKEN_REUSE_DETECTED'
                  AND reuse_detected_at = revoked_at
                """.trimIndent(),
                Int::class.java,
                familyId,
            ),
        ).isEqualTo(1)
        assertThat(
            post(
                "/v1/auth/refresh",
                RefreshTokenRequest(issuedSuccessor),
                mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
            ).statusCode(),
        ).isEqualTo(HttpStatus.UNAUTHORIZED.value())
    }

    @Test
    fun `simultaneously started logout and refresh leave the family logged out`() {
        val unique = UUID.randomUUID().toString().take(8)
        val email = "logout-race-$unique@example.ru"
        val password = "ValidPassword-$unique"
        registerAndConfirm(email, password)
        val login = post("/v1/auth/email/login", EmailLoginRequest(email, password, "logout-race-device"))
        val currentRefresh = objectMapper.readTree(login.body()).path("refreshToken").stringValue()
        val currentCredentialId = UUID.fromString(currentRefresh.split('.', limit = 3)[1])
        val familyId = requireNotNull(
            jdbc.queryForObject(
                "SELECT family_id FROM refresh_credentials WHERE id = ?",
                UUID::class.java,
                currentCredentialId,
            ),
        )

        val outcomes = simultaneously(
            listOf(
                { post("/v1/auth/logout", RefreshTokenRequest(currentRefresh)) },
                {
                    post(
                        "/v1/auth/refresh",
                        RefreshTokenRequest(currentRefresh),
                        mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
                    )
                },
            ),
        )
        assertThat(outcomes.first().statusCode()).isEqualTo(HttpStatus.NO_CONTENT.value())
        assertThat(outcomes.last().statusCode())
            .isIn(HttpStatus.OK.value(), HttpStatus.UNAUTHORIZED.value())
        assertThat(
            jdbc.queryForObject(
                "SELECT status || ':' || revoke_reason FROM refresh_families WHERE id = ?",
                String::class.java,
                familyId,
            ),
        ).isEqualTo("REVOKED:LOGOUT")

        val possiblyIssuedSuccessor = outcomes.last().takeIf { it.statusCode() == HttpStatus.OK.value() }
            ?.let { objectMapper.readTree(it.body()).path("refreshToken").stringValue() }
        listOfNotNull(currentRefresh, possiblyIssuedSuccessor).forEach { token ->
            assertThat(
                post(
                    "/v1/auth/refresh",
                    RefreshTokenRequest(token),
                    mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
                ).statusCode(),
            ).isEqualTo(HttpStatus.UNAUTHORIZED.value())
        }
    }

    @Test
    fun `logout before refresh leaves the presented family logged out`() {
        val unique = UUID.randomUUID().toString().take(8)
        val email = "logout-first-$unique@example.ru"
        val password = "ValidPassword-$unique"
        registerAndConfirm(email, password)
        val login = post("/v1/auth/email/login", EmailLoginRequest(email, password, "logout-first-device"))
        val refreshToken = objectMapper.readTree(login.body()).path("refreshToken").stringValue()
        val credentialId = UUID.fromString(refreshToken.split('.', limit = 3)[1])
        val familyId = requireNotNull(
            jdbc.queryForObject(
                "SELECT family_id FROM refresh_credentials WHERE id = ?",
                UUID::class.java,
                credentialId,
            ),
        )

        assertThat(post("/v1/auth/logout", RefreshTokenRequest(refreshToken)).statusCode())
            .isEqualTo(HttpStatus.NO_CONTENT.value())
        assertThat(
            post(
                "/v1/auth/refresh",
                RefreshTokenRequest(refreshToken),
                mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
            ).statusCode(),
        ).isEqualTo(HttpStatus.UNAUTHORIZED.value())
        assertThat(
            jdbc.queryForObject(
                "SELECT status || ':' || revoke_reason FROM refresh_families WHERE id = ?",
                String::class.java,
                familyId,
            ),
        ).isEqualTo("REVOKED:LOGOUT")
    }

    @Test
    fun `refresh before logout lets redeemed predecessor log out the rotated family`() {
        val unique = UUID.randomUUID().toString().take(8)
        val email = "refresh-first-$unique@example.ru"
        val password = "ValidPassword-$unique"
        registerAndConfirm(email, password)
        val login = post("/v1/auth/email/login", EmailLoginRequest(email, password, "refresh-first-device"))
        val predecessor = objectMapper.readTree(login.body()).path("refreshToken").stringValue()
        val predecessorId = UUID.fromString(predecessor.split('.', limit = 3)[1])
        val familyId = requireNotNull(
            jdbc.queryForObject(
                "SELECT family_id FROM refresh_credentials WHERE id = ?",
                UUID::class.java,
                predecessorId,
            ),
        )
        val refresh = post(
            "/v1/auth/refresh",
            RefreshTokenRequest(predecessor),
            mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
        )
        assertThat(refresh.statusCode()).isEqualTo(HttpStatus.OK.value())
        val successor = objectMapper.readTree(refresh.body()).path("refreshToken").stringValue()

        assertThat(post("/v1/auth/logout", RefreshTokenRequest(predecessor)).statusCode())
            .isEqualTo(HttpStatus.NO_CONTENT.value())
        assertThat(
            post(
                "/v1/auth/refresh",
                RefreshTokenRequest(successor),
                mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
            ).statusCode(),
        ).isEqualTo(HttpStatus.UNAUTHORIZED.value())
        assertThat(
            jdbc.queryForObject(
                "SELECT status || ':' || revoke_reason FROM refresh_families WHERE id = ?",
                String::class.java,
                familyId,
            ),
        ).isEqualTo("REVOKED:LOGOUT")
    }

    @Test
    fun `resend preserves prior link and logout is idempotent`() {
        val unique = UUID.randomUUID().toString().take(8)
        val email = "lifecycle-$unique@example.ru"
        val password = "ValidPassword-$unique"
        val registrationProof = registrationProof()
        val registrationAttemptId = UUID.randomUUID()

        assertThat(
            post(
                "/v1/auth/email/register",
                EmailRegistrationRequest(registrationAttemptId, email, password, registrationProof, "ru-RU"),
            ).statusCode(),
        ).isEqualTo(HttpStatus.ACCEPTED.value())
        val originalToken = latestVerificationToken(email)
        val originalTokenId = UUID.fromString(originalToken.split('.', limit = 4)[2])
        jdbc.update(
            "UPDATE registration_attempts SET created_at = created_at - interval '2 minutes' WHERE id = ?",
            registrationAttemptId,
        )
        jdbc.update(
            "UPDATE registration_verification_tokens SET issued_at = issued_at - interval '2 minutes' WHERE id = ?",
            originalTokenId,
        )

        val resend = post(
            "/v1/auth/email/verification/resend",
            mapOf(
                "registrationAttemptId" to registrationAttemptId.toString(),
                "email" to email,
                "registrationProof" to registrationProof,
            ),
        )

        assertThat(resend.statusCode()).isEqualTo(HttpStatus.ACCEPTED.value())
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM registration_attempts WHERE email = ?",
                Int::class.java,
                email,
            ),
        ).isEqualTo(1)
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM registration_verification_tokens WHERE attempt_id = ?",
                Int::class.java,
                registrationAttemptId,
            ),
        ).isEqualTo(2)
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM registration_attempts WHERE id = ? AND locale = 'ru-RU'",
                Int::class.java,
                registrationAttemptId,
            ),
        ).isEqualTo(1)
        assertThat(
            post(
                "/v1/auth/email/verification/confirm",
                EmailVerificationConfirmRequest(originalToken, registrationProof),
            ).statusCode(),
        ).isEqualTo(HttpStatus.NO_CONTENT.value())

        val login = post(
            "/v1/auth/email/login",
            EmailLoginRequest(email, password, "lifecycle-device"),
        )
        assertThat(login.statusCode()).isEqualTo(HttpStatus.OK.value())
        val refreshToken = objectMapper.readTree(login.body()).path("refreshToken").stringValue()

        repeat(2) {
            assertThat(post("/v1/auth/logout", RefreshTokenRequest(refreshToken)).statusCode())
                .isEqualTo(HttpStatus.NO_CONTENT.value())
        }
        assertThat(
            post(
                "/v1/auth/refresh",
                RefreshTokenRequest(refreshToken),
                mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
            ).statusCode(),
        ).isEqualTo(HttpStatus.UNAUTHORIZED.value())
    }

    @Test
    fun `unknown and wrong login expose the same response`() {
        val unique = UUID.randomUUID().toString().take(8)
        val existingEmail = "login-$unique@example.ru"
        val correctPassword = "ValidPassword-$unique"
        registerAndConfirm(existingEmail, correctPassword)
        val unknown = post(
            "/v1/auth/email/login",
            EmailLoginRequest("unknown-${UUID.randomUUID()}@example.ru", "ValidPassword-123", null),
        )
        val wrong = post(
            "/v1/auth/email/login",
            EmailLoginRequest(existingEmail, "WrongPassword-123", null),
        )

        assertThat(unknown.statusCode()).isEqualTo(HttpStatus.UNAUTHORIZED.value())
        assertThat(wrong.statusCode()).isEqualTo(unknown.statusCode())
        assertThat(objectMapper.readTree(wrong.body()).path("code").stringValue())
            .isEqualTo(objectMapper.readTree(unknown.body()).path("code").stringValue())
    }

    @Test
    fun `failed login while locked does not mutate or extend the lock`() {
        val unique = UUID.randomUUID().toString().take(8)
        val email = "locked-$unique@example.ru"
        registerAndConfirm(email, "ValidPassword-$unique")
        jdbc.update(
            """
            UPDATE email_credentials
            SET failed_login_count = 5, locked_until = clock_timestamp() + interval '30 seconds'
            WHERE email = ?
            """.trimIndent(),
            email,
        )
        val lockBefore = lockedUntil(email)

        val response = post(
            "/v1/auth/email/login",
            EmailLoginRequest(email, "DummyPassword-OnlyForEqualWork-1", null),
        )

        assertThat(response.statusCode()).isEqualTo(HttpStatus.UNAUTHORIZED.value())
        assertThat(
            jdbc.queryForObject(
                "SELECT failed_login_count FROM email_credentials WHERE email = ?",
                Int::class.java,
                email,
            ),
        ).isEqualTo(5)
        assertThat(lockedUntil(email)).isEqualTo(lockBefore)
    }

    @Test
    fun `correct password while locked does not extend the lock`() {
        val unique = UUID.randomUUID().toString().take(8)
        val email = "correct-locked-$unique@example.ru"
        val password = "ValidPassword-$unique"
        registerAndConfirm(email, password)
        jdbc.update(
            """
            UPDATE email_credentials
            SET failed_login_count = 5, locked_until = clock_timestamp() + interval '30 seconds'
            WHERE email = ?
            """.trimIndent(),
            email,
        )
        val lockBefore = lockedUntil(email)

        val response = post("/v1/auth/email/login", EmailLoginRequest(email, password, null))

        assertThat(response.statusCode()).isEqualTo(HttpStatus.UNAUTHORIZED.value())
        assertThat(
            jdbc.queryForObject(
                "SELECT failed_login_count FROM email_credentials WHERE email = ?",
                Int::class.java,
                email,
            ),
        ).isEqualTo(5)
        assertThat(lockedUntil(email)).isEqualTo(lockBefore)
    }

    @Test
    fun `runtime probes expose minimal status while actuator web endpoints stay disabled`() {
        val health = get("/healthz")
        val readiness = get("/readyz")
        val actuatorHealth = get("/actuator/health")
        val actuatorInfo = get("/actuator/info")

        assertThat(health.statusCode()).isEqualTo(HttpStatus.OK.value())
        assertThat(readiness.statusCode()).isEqualTo(HttpStatus.OK.value())
        val healthBody = objectMapper.readTree(health.body())
        val readinessBody = objectMapper.readTree(readiness.body())
        assertThat(healthBody.size()).isEqualTo(1)
        assertThat(healthBody.path("status").stringValue()).isEqualTo("ok")
        assertThat(readinessBody.size()).isEqualTo(1)
        assertThat(readinessBody.path("status").stringValue()).isEqualTo("ok")
        assertThat(actuatorHealth.statusCode()).isEqualTo(HttpStatus.NOT_FOUND.value())
        assertThat(actuatorInfo.statusCode()).isEqualTo(HttpStatus.NOT_FOUND.value())
    }

    @Test
    fun `jwks endpoint exposes public keys only`() {
        val jwks = get("/v1/auth/jwks")

        assertThat(jwks.statusCode()).isEqualTo(HttpStatus.OK.value())
        assertThat(jwks.headers().firstValue("Cache-Control").orElseThrow()).contains("max-age=300")
        val keys = objectMapper.readTree(jwks.body()).path("keys")
        assertThat(keys.isArray).isTrue()
        assertThat(keys).isNotEmpty()
        assertThat(jwks.body()).doesNotContain("\"d\"")
    }

    @Test
    fun `readiness remains healthy while nats is unavailable`() {
        nats.dockerClient.pauseContainerCmd(nats.containerId).exec()
        try {
            assertThat(get("/readyz").statusCode()).isEqualTo(HttpStatus.OK.value())
        } finally {
            nats.dockerClient.unpauseContainerCmd(nats.containerId).exec()
        }
    }

    @Test
    fun `readiness fails within a bounded time while postgres is unavailable`() {
        postgres.dockerClient.pauseContainerCmd(postgres.containerId).exec()
        val startedAt = System.nanoTime()
        val (response, elapsed) = try {
            val readiness = get("/readyz")
            readiness to Duration.ofNanos(System.nanoTime() - startedAt)
        } finally {
            postgres.dockerClient.unpauseContainerCmd(postgres.containerId).exec()
        }

        assertThat(response.statusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE.value())
        assertThat(objectMapper.readTree(response.body()).path("status").stringValue()).isEqualTo("not_ready")
        assertThat(elapsed).isLessThan(Duration.ofSeconds(5))
        await().atMost(Duration.ofSeconds(10)).untilAsserted {
            assertThat(get("/readyz").statusCode()).isEqualTo(HttpStatus.OK.value())
        }
    }

    @Test
    fun `login rejects invalid device ids and transport rejects oversized bodies`() {
        val invalidDevice = post(
            "/v1/auth/email/login",
            EmailLoginRequest("nobody@example.ru", "ValidPassword-123", " "),
        )
        val oversized = postRaw(
            "/v1/auth/email/login",
            "{\"padding\":\"${"x".repeat(17 * 1_024)}\"}",
        )

        assertThat(invalidDevice.statusCode()).isEqualTo(HttpStatus.BAD_REQUEST.value())
        assertThat(objectMapper.readTree(invalidDevice.body()).path("code").stringValue())
            .isEqualTo("INVALID_DEVICE_ID")
        assertThat(oversized.statusCode()).isEqualTo(HttpStatus.CONTENT_TOO_LARGE.value())
        val oversizedError = objectMapper.readTree(oversized.body())
        assertThat(oversizedError.path("code").stringValue()).isEqualTo("PAYLOAD_TOO_LARGE")
        assertThat(oversizedError.path("requestId").stringValue())
            .isEqualTo(oversized.headers().firstValue("X-Request-Id").orElseThrow())
    }

    @Test
    fun `auth requests reject scalar coercion before authentication`() {
        val response = post("/v1/auth/email/login", mapOf("email" to "login@example.ru", "password" to 12345))
        assertThat(response.statusCode()).isEqualTo(HttpStatus.BAD_REQUEST.value())
    }

    @Test
    fun `registration requires a textual UUID even when the JSON decoder supports binary encodings`() {
        val response = post(
            "/v1/auth/email/register",
            mapOf(
                "email" to "schema@example.ru",
                "password" to "synthetic-password",
                "registrationAttemptId" to Base64.getEncoder().encodeToString(ByteArray(16)),
                "registrationProof" to registrationProof(),
            ),
        )
        assertThat(response.statusCode()).isEqualTo(HttpStatus.BAD_REQUEST.value())
    }

    @Test
    fun `refresh and logout enforce the transport token bounds`() {
        val statuses = listOf(31, 513).flatMap { length ->
            val request = RefreshTokenRequest("x".repeat(length))
            listOf(
                post("/v1/auth/refresh", request, mapOf("Idempotency-Key" to UUID.randomUUID().toString())).statusCode(),
                post("/v1/auth/logout", request).statusCode(),
            )
        }
        assertThat(statuses).containsOnly(HttpStatus.BAD_REQUEST.value())
    }

    @Test
    fun `reuse logout and refresh racing on one family cannot leave a live successor`() {
        val email = "three-way-${UUID.randomUUID()}@example.ru"
        val password = "synthetic-password"
        registerAndConfirm(email, password)
        val login = post("/v1/auth/email/login", EmailLoginRequest(email, password))
        val first = objectMapper.readTree(login.body()).path("refreshToken").stringValue()
        fun rotate(token: String, key: UUID = UUID.randomUUID()) =
            post("/v1/auth/refresh", RefreshTokenRequest(token), mapOf("Idempotency-Key" to key.toString()))

        val key = UUID.randomUUID()
        val rotated = rotate(first, key)
        assertThat(rotated.statusCode()).isEqualTo(200)
        val current = objectMapper.readTree(rotated.body()).path("refreshToken").stringValue()
        val changed = first.substringBeforeLast('.') + "." + registrationProof()
        assertThat(rotate(changed, key).statusCode()).isEqualTo(401)
        assertThat(objectMapper.readTree(rotate(first, key).body()).path("refreshToken").stringValue()).isEqualTo(current)

        val (rotation, logout, reuse) = simultaneously(
            listOf({ rotate(current) }, { post("/v1/auth/logout", RefreshTokenRequest(first)) }, { rotate(first) }),
        )
        assertThat(logout.statusCode()).isEqualTo(204)
        assertThat(reuse.statusCode()).isEqualTo(401)
        assertThat(rotation.statusCode()).isIn(200, 401)
        if (rotation.statusCode() == 200) {
            assertThat(rotate(objectMapper.readTree(rotation.body()).path("refreshToken").stringValue()).statusCode())
                .isEqualTo(401)
        }
        assertThat(rotate(current).statusCode()).isEqualTo(401)
        assertThat(rotate(first, key).statusCode()).isEqualTo(401)
    }

    @Test
    fun `refresh requires a valid idempotency key header`() {
        val missing = post("/v1/auth/refresh", RefreshTokenRequest("x".repeat(32)))
        val malformed = post(
            "/v1/auth/refresh",
            RefreshTokenRequest("x".repeat(32)),
            mapOf("Idempotency-Key" to "not-a-uuid"),
        )
        val predictable = post(
            "/v1/auth/refresh",
            RefreshTokenRequest("x".repeat(32)),
            mapOf("Idempotency-Key" to "00000000-0000-0000-0000-000000000000"),
        )

        assertThat(missing.statusCode()).isEqualTo(HttpStatus.BAD_REQUEST.value())
        assertThat(malformed.statusCode()).isEqualTo(HttpStatus.BAD_REQUEST.value())
        val abbreviated = post(
            "/v1/auth/refresh",
            RefreshTokenRequest("x".repeat(32)),
            mapOf("Idempotency-Key" to "1-1-4000-8000-1"),
        )
        assertThat(abbreviated.statusCode()).isEqualTo(HttpStatus.BAD_REQUEST.value())
        assertThat(predictable.statusCode()).isEqualTo(HttpStatus.BAD_REQUEST.value())
    }

    @Test
    fun `account deletion is irreversible idempotent and closes login and every refresh family`() {
        val unique = UUID.randomUUID().toString().take(8)
        val email = "delete-$unique@example.ru"
        val password = "ValidPassword-$unique"
        registerAndConfirm(email, password)
        val firstLogin = post("/v1/auth/email/login", EmailLoginRequest(email, password, "delete-device-a"))
        val secondLogin = post("/v1/auth/email/login", EmailLoginRequest(email, password, "delete-device-b"))
        assertThat(firstLogin.statusCode()).isEqualTo(HttpStatus.OK.value())
        assertThat(secondLogin.statusCode()).isEqualTo(HttpStatus.OK.value())
        val loginBody = objectMapper.readTree(firstLogin.body())
        val accountId = UUID.fromString(loginBody.path("user").path("id").stringValue())
        val accessToken = loginBody.path("accessToken").stringValue()
        val refreshToken = loginBody.path("refreshToken").stringValue()
        val firstKey = UUID.randomUUID().toString()

        val accepted = post(
            "/v1/auth/account-deletion-requests",
            AccountDeletionRequest(password),
            mapOf("Authorization" to "Bearer $accessToken", "Idempotency-Key" to firstKey),
        )

        assertThat(accepted.statusCode()).isEqualTo(HttpStatus.ACCEPTED.value())
        assertTokenResponseIsNotCacheable(accepted)
        val acceptedBody = objectMapper.readTree(accepted.body())
        val deletionRequestId = UUID.fromString(acceptedBody.path("deletionRequestId").stringValue())
        assertThat(deletionRequestId.version()).isEqualTo(7)
        assertThat(acceptedBody.path("status").stringValue()).isEqualTo("DELETION_PENDING")
        assertThat(Instant.parse(acceptedBody.path("requestedAt").stringValue())).isNotNull()
        assertThat(
            jdbc.queryForObject("SELECT status FROM accounts WHERE id = ?", String::class.java, accountId),
        ).isEqualTo("DELETION_PENDING")
        assertThat(lockedUntil(email)).isEqualTo(Instant.parse("9999-12-31T23:59:59.999999Z"))
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM refresh_families WHERE account_id = ? AND status = 'ACTIVE'",
                Int::class.java,
                accountId,
            ),
        ).isZero()
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM refresh_families WHERE account_id = ? AND revoke_reason = 'LOGOUT'",
                Int::class.java,
                accountId,
            ),
        ).isEqualTo(2)

        val exactRetry = post(
            "/v1/auth/account-deletion-requests",
            AccountDeletionRequest(password),
            mapOf("Authorization" to "Bearer $accessToken", "Idempotency-Key" to firstKey),
        )
        val differentKeyRetry = post(
            "/v1/auth/account-deletion-requests",
            AccountDeletionRequest(password),
            mapOf("Authorization" to "Bearer $accessToken", "Idempotency-Key" to UUID.randomUUID().toString()),
        )
        assertThat(exactRetry.statusCode()).isEqualTo(HttpStatus.ACCEPTED.value())
        assertThat(differentKeyRetry.statusCode()).isEqualTo(HttpStatus.ACCEPTED.value())
        assertThat(exactRetry.body()).isEqualTo(accepted.body())
        assertThat(differentKeyRetry.body()).isEqualTo(accepted.body())
        listOf(firstKey, UUID.randomUUID().toString()).forEach { retryKey ->
            val wrongPasswordRetry = post(
                "/v1/auth/account-deletion-requests",
                AccountDeletionRequest("WrongPassword-$unique"),
                mapOf("Authorization" to "Bearer $accessToken", "Idempotency-Key" to retryKey),
            )
            assertThat(wrongPasswordRetry.statusCode()).isEqualTo(HttpStatus.UNAUTHORIZED.value())
            assertThat(objectMapper.readTree(wrongPasswordRetry.body()).path("code").stringValue())
                .isEqualTo("INVALID_CREDENTIALS")
        }
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM account_deletion_requests WHERE account_id = ?",
                Int::class.java,
                accountId,
            ),
        ).isEqualTo(1)
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'account.deletion.requested'",
                Int::class.java,
                accountId.toString(),
            ),
        ).isEqualTo(1)
        val payloadJson = requireNotNull(
            jdbc.queryForObject(
                """
                SELECT o.payload::text FROM outbox_events o
                JOIN account_deletion_requests d ON d.replay_event_id = o.event_id
                    AND d.account_id::text = o.aggregate_id
                WHERE o.aggregate_id = ? AND o.event_type = 'account.deletion.requested'
                """.trimIndent(),
                String::class.java,
                accountId.toString(),
            ),
        )
        val payload = objectMapper.readTree(payloadJson)
        assertThat(payload.size()).isEqualTo(3)
        assertThat(payload.path("accountId").stringValue()).isEqualTo(accountId.toString())
        assertThat(payload.path("deletionRequestId").stringValue()).isEqualTo(deletionRequestId.toString())
        assertThat(Instant.parse(payload.path("requestedAt").stringValue()))
            .isEqualTo(Instant.parse(acceptedBody.path("requestedAt").stringValue()))
        assertThat(payloadJson).doesNotContain(email, password, accessToken, firstKey)
        await().atMost(Duration.ofSeconds(10)).untilAsserted {
            assertThat(
                jdbc.queryForObject(
                    """
                    SELECT count(*) FROM outbox_events
                    WHERE aggregate_id = ? AND event_type = 'account.deletion.requested'
                      AND published_at IS NOT NULL
                    """.trimIndent(),
                    Int::class.java,
                    accountId.toString(),
                ),
            ).isEqualTo(1)
        }
        assertPublishedEnvelope(accountId, "account.deletion.requested")

        assertThat(
            post(
                "/v1/auth/refresh",
                RefreshTokenRequest(refreshToken),
                mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
            ).statusCode(),
        ).isEqualTo(HttpStatus.UNAUTHORIZED.value())
        assertThat(
            post("/v1/auth/email/login", EmailLoginRequest(email, password, null)).statusCode(),
        ).isEqualTo(HttpStatus.UNAUTHORIZED.value())
        // Deletion revokes refresh families; this access token remains valid until exp.
        assertAccessTokenVerifies(accessToken, accountId)
    }

    @Test
    fun `account deletion validates bearer key and password without recording failed requests`() {
        val unique = UUID.randomUUID().toString().take(8)
        val email = "delete-validation-$unique@example.ru"
        val password = "ValidPassword-$unique"
        registerAndConfirm(email, password)
        val login = post("/v1/auth/email/login", EmailLoginRequest(email, password, null))
        val loginBody = objectMapper.readTree(login.body())
        val accountId = UUID.fromString(loginBody.path("user").path("id").stringValue())
        val accessToken = loginBody.path("accessToken").stringValue()
        val tokenParts = accessToken.split('.')
        val tamperedSignature = tokenParts[2].toCharArray().also { chars ->
            chars[0] = if (chars[0] == 'A') 'B' else 'A'
        }.concatToString()
        val tamperedToken = "${tokenParts[0]}.${tokenParts[1]}.$tamperedSignature"
        val requestBody = AccountDeletionRequest(password)

        val missingAccess = post(
            "/v1/auth/account-deletion-requests",
            requestBody,
            mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
        )
        val invalidSignature = post(
            "/v1/auth/account-deletion-requests",
            requestBody,
            mapOf(
                "Authorization" to "Bearer $tamperedToken",
                "Idempotency-Key" to UUID.randomUUID().toString(),
            ),
        )
        val missingKey = post(
            "/v1/auth/account-deletion-requests",
            requestBody,
            mapOf("Authorization" to "Bearer $accessToken"),
        )
        val malformedKey = post(
            "/v1/auth/account-deletion-requests",
            requestBody,
            mapOf("Authorization" to "Bearer $accessToken", "Idempotency-Key" to "not-a-uuid"),
        )
        val abbreviatedKey = post(
            "/v1/auth/account-deletion-requests",
            requestBody,
            mapOf("Authorization" to "Bearer $accessToken", "Idempotency-Key" to "1-1-4000-8000-1"),
        )
        val nonRandomKey = post(
            "/v1/auth/account-deletion-requests",
            requestBody,
            mapOf(
                "Authorization" to "Bearer $accessToken",
                "Idempotency-Key" to "00000000-0000-0000-0000-000000000000",
            ),
        )
        val wrongPassword = post(
            "/v1/auth/account-deletion-requests",
            AccountDeletionRequest("WrongPassword-$unique"),
            mapOf("Authorization" to "Bearer $accessToken", "Idempotency-Key" to UUID.randomUUID().toString()),
        )

        assertThat(missingAccess.statusCode()).isEqualTo(HttpStatus.UNAUTHORIZED.value())
        assertThat(missingAccess.headers().firstValue("WWW-Authenticate")).hasValue("Bearer")
        assertThat(invalidSignature.statusCode()).isEqualTo(HttpStatus.UNAUTHORIZED.value())
        assertThat(invalidSignature.headers().firstValue("WWW-Authenticate")).hasValue("Bearer")
        assertThat(objectMapper.readTree(invalidSignature.body()).path("code").stringValue())
            .isEqualTo("INVALID_ACCESS_TOKEN")
        assertThat(missingKey.statusCode()).isEqualTo(HttpStatus.BAD_REQUEST.value())
        assertThat(malformedKey.statusCode()).isEqualTo(HttpStatus.BAD_REQUEST.value())
        assertThat(abbreviatedKey.statusCode()).isEqualTo(HttpStatus.BAD_REQUEST.value())
        assertThat(nonRandomKey.statusCode()).isEqualTo(HttpStatus.BAD_REQUEST.value())
        assertThat(wrongPassword.statusCode()).isEqualTo(HttpStatus.UNAUTHORIZED.value())
        assertThat(objectMapper.readTree(wrongPassword.body()).path("code").stringValue())
            .isEqualTo("INVALID_CREDENTIALS")
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM account_deletion_requests WHERE account_id = ?",
                Int::class.java,
                accountId,
            ),
        ).isZero()
        assertThat(
            jdbc.queryForObject("SELECT status FROM accounts WHERE id = ?", String::class.java, accountId),
        ).isEqualTo("ACTIVE")
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'account.deletion.requested'",
                Int::class.java,
                accountId.toString(),
            ),
        ).isZero()
    }

    @Test
    fun `parallel account deletion keys converge on one request and one event`() {
        val unique = UUID.randomUUID().toString().take(8)
        val email = "delete-race-$unique@example.ru"
        val password = "ValidPassword-$unique"
        registerAndConfirm(email, password)
        val loginBody = objectMapper.readTree(
            post("/v1/auth/email/login", EmailLoginRequest(email, password, null)).body(),
        )
        val accountId = UUID.fromString(loginBody.path("user").path("id").stringValue())
        val accessToken = loginBody.path("accessToken").stringValue()
        val sharedKey = UUID.randomUUID().toString()
        val keys = listOf(sharedKey, sharedKey, UUID.randomUUID().toString(), UUID.randomUUID().toString())

        val responses = simultaneously(
            keys.map { key ->
                {
                    post(
                        "/v1/auth/account-deletion-requests",
                        AccountDeletionRequest(password),
                        mapOf("Authorization" to "Bearer $accessToken", "Idempotency-Key" to key),
                    )
                }
            },
        )

        assertThat(responses.map { it.statusCode() }).containsOnly(HttpStatus.ACCEPTED.value())
        assertThat(responses.map { it.body() }.distinct()).hasSize(1)
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM account_deletion_requests WHERE account_id = ?",
                Int::class.java,
                accountId,
            ),
        ).isEqualTo(1)
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'account.deletion.requested'",
                Int::class.java,
                accountId.toString(),
            ),
        ).isEqualTo(1)
    }

    @Test
    fun `outbox failure rolls back account deletion request status and session revocation`() {
        val unique = UUID.randomUUID().toString().take(8)
        val email = "delete-rollback-$unique@example.ru"
        val password = "ValidPassword-$unique"
        registerAndConfirm(email, password)
        val loginBody = objectMapper.readTree(
            post("/v1/auth/email/login", EmailLoginRequest(email, password, null)).body(),
        )
        val accountId = UUID.fromString(loginBody.path("user").path("id").stringValue())
        val accessToken = loginBody.path("accessToken").stringValue()
        jdbc.update(
            """
            ALTER TABLE outbox_events
            ADD CONSTRAINT ck_test_reject_deletion_event
            CHECK (
                event_type <> 'account.deletion.requested'
                OR aggregate_id <> '${accountId}'
            ) NOT VALID
            """.trimIndent(),
        )
        val response = try {
            post(
                "/v1/auth/account-deletion-requests",
                AccountDeletionRequest(password),
                mapOf(
                    "Authorization" to "Bearer $accessToken",
                    "Idempotency-Key" to UUID.randomUUID().toString(),
                ),
            )
        } finally {
            jdbc.update("ALTER TABLE outbox_events DROP CONSTRAINT ck_test_reject_deletion_event")
        }

        assertThat(response.statusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR.value())
        assertThat(
            jdbc.queryForObject("SELECT status FROM accounts WHERE id = ?", String::class.java, accountId),
        ).isEqualTo("ACTIVE")
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM refresh_families WHERE account_id = ? AND status = 'ACTIVE'",
                Int::class.java,
                accountId,
            ),
        ).isEqualTo(1)
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM account_deletion_requests WHERE account_id = ?",
                Int::class.java,
                accountId,
            ),
        ).isZero()
    }

    @Test
    fun `login and refresh races cannot leave an active session after account deletion`() {
        val loginRaceUnique = UUID.randomUUID().toString().take(8)
        val loginRaceEmail = "delete-login-race-$loginRaceUnique@example.ru"
        val loginRacePassword = "ValidPassword-$loginRaceUnique"
        registerAndConfirm(loginRaceEmail, loginRacePassword)
        val loginRaceBody = objectMapper.readTree(
            post("/v1/auth/email/login", EmailLoginRequest(loginRaceEmail, loginRacePassword, "existing")).body(),
        )
        val loginRaceAccount = UUID.fromString(loginRaceBody.path("user").path("id").stringValue())
        val loginRaceAccess = loginRaceBody.path("accessToken").stringValue()

        val loginRace = simultaneously(
            listOf(
                { post("/v1/auth/email/login", EmailLoginRequest(loginRaceEmail, loginRacePassword, "racing")) },
                {
                    post(
                        "/v1/auth/account-deletion-requests",
                        AccountDeletionRequest(loginRacePassword),
                        mapOf(
                            "Authorization" to "Bearer $loginRaceAccess",
                            "Idempotency-Key" to UUID.randomUUID().toString(),
                        ),
                    )
                },
            ),
        )
        assertThat(loginRace.map { it.statusCode() })
            .contains(HttpStatus.ACCEPTED.value())
            .allMatch { it == HttpStatus.ACCEPTED.value() || it == HttpStatus.OK.value() || it == HttpStatus.UNAUTHORIZED.value() }
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM refresh_families WHERE account_id = ? AND status = 'ACTIVE'",
                Int::class.java,
                loginRaceAccount,
            ),
        ).isZero()

        val refreshRaceUnique = UUID.randomUUID().toString().take(8)
        val refreshRaceEmail = "delete-refresh-race-$refreshRaceUnique@example.ru"
        val refreshRacePassword = "ValidPassword-$refreshRaceUnique"
        registerAndConfirm(refreshRaceEmail, refreshRacePassword)
        val refreshRaceBody = objectMapper.readTree(
            post("/v1/auth/email/login", EmailLoginRequest(refreshRaceEmail, refreshRacePassword, "existing")).body(),
        )
        val refreshRaceAccount = UUID.fromString(refreshRaceBody.path("user").path("id").stringValue())
        val refreshRaceAccess = refreshRaceBody.path("accessToken").stringValue()
        val refreshRaceToken = refreshRaceBody.path("refreshToken").stringValue()

        val refreshRace = simultaneously(
            listOf(
                {
                    post(
                        "/v1/auth/refresh",
                        RefreshTokenRequest(refreshRaceToken),
                        mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
                    )
                },
                {
                    post(
                        "/v1/auth/account-deletion-requests",
                        AccountDeletionRequest(refreshRacePassword),
                        mapOf(
                            "Authorization" to "Bearer $refreshRaceAccess",
                            "Idempotency-Key" to UUID.randomUUID().toString(),
                        ),
                    )
                },
            ),
        )
        assertThat(refreshRace.map { it.statusCode() })
            .contains(HttpStatus.ACCEPTED.value())
            .allMatch { it == HttpStatus.ACCEPTED.value() || it == HttpStatus.OK.value() || it == HttpStatus.UNAUTHORIZED.value() }
        assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM refresh_families WHERE account_id = ? AND status = 'ACTIVE'",
                Int::class.java,
                refreshRaceAccount,
            ),
        ).isZero()
    }

    @Test
    fun `request bodies and SQL parameters have explicit INFO logger overrides`(@Autowired environment: Environment) {
        for (logger in listOf(
            "org.springframework.web.method",
            "org.springframework.web.servlet.mvc.method.annotation",
            "org.springframework.web.HttpLogging",
            "org.springframework.jdbc.core.StatementCreatorUtils",
            "org.postgresql",
        )) {
            assertThat(environment.getProperty("logging.level.$logger")).describedAs(logger).isEqualTo("INFO")
        }
    }

    @Test
    fun `authenticator is bound to the setup session and enforces login rotation and one-time recovery`() {
        val email = "factor-${UUID.randomUUID()}@example.ru"
        val password = "FactorPassword-${UUID.randomUUID()}"
        registerAndConfirm(email, password)
        fun login(code: String? = null) = post(
            "/v1/auth/email/login", EmailLoginRequest(email, password, "factor-test", secondFactor = code),
        )
        val owner = objectMapper.readTree(login().body())
        val accountId = UUID.fromString(owner.path("user").path("id").stringValue())
        val access = owner.path("accessToken").stringValue()
        val headers = mapOf("Authorization" to "Bearer $access")
        fun enabled() = objectMapper.readTree(get("/v1/auth/account", access).body())
            .required("twoFactorEnabled").booleanValue()
        val setupPath = "/v1/auth/two-factor/setup"
        val auth = mapOf("currentPassword" to password)
        fun proof(code: String) = auth + ("secondFactor" to code)
        fun factor(action: String, code: String) = post("/v1/auth/two-factor/$action", proof(code), headers)
        fun assertChallenge(response: HttpResponse<String>) {
            assertThat(response.statusCode()).isEqualTo(401)
            assertThat(objectMapper.readTree(response.body()).path("code").stringValue())
                .isEqualTo("SECOND_FACTOR_REQUIRED")
        }

        assertThat(enabled()).isFalse()
        assertThat(post(setupPath, auth).statusCode()).isEqualTo(401)
        assertThat(post(setupPath, mapOf("currentPassword" to "wrong"), headers).statusCode()).isEqualTo(401)
        val setup = post(setupPath, auth, headers)
        assertThat(setup.statusCode()).isEqualTo(200)
        assertTokenResponseIsNotCacheable(setup)
        assertThat(enabled()).isFalse()
        val pendingLogin = login()
        assertThat(pendingLogin.statusCode()).isEqualTo(200)
        val other = objectMapper.readTree(pendingLogin.body())
        val oldHeaders = mapOf("Authorization" to "Bearer ${other.path("accessToken").stringValue()}")
        val body = objectMapper.readTree(setup.body())
        val secret = body.path("secret").stringValue()
        assertThat(body.path("provisioningUri").stringValue())
            .startsWith("otpauth://totp/Ritoma:").contains("?secret=$secret&issuer=Ritoma")
        val seed = Base32.decode(secret)
        val step = currentTotpStep()
        val code = totp(seed, step)
        assertChallenge(post("/v1/auth/two-factor/confirm", proof(code), oldHeaders))
        val confirmed = factor("confirm", code)
        assertThat(confirmed.statusCode()).isEqualTo(200)
        assertTokenResponseIsNotCacheable(confirmed)
        assertThat(enabled()).isTrue()
        val codes = objectMapper.readTree(confirmed.body()).path("recoveryCodes")
        val recovery = List(codes.size()) { index -> codes.path(index).stringValue() }
        assertThat(recovery).hasSize(10).doesNotHaveDuplicates()
        assertThat(recovery.all { it.matches(Regex("[0-9a-f]{32}")) }).isTrue()
        assertThat(post(setupPath, auth, oldHeaders).statusCode()).isEqualTo(401)
        assertThat(post(setupPath, auth, headers).statusCode()).isEqualTo(400)
        assertChallenge(post("/v1/auth/password/change", auth + ("newPassword" to "New-$password"), headers))
        assertChallenge(post("/v1/auth/sessions/revoke", mapOf("currentPassword" to password, "all" to true), headers))
        assertChallenge(login())
        assertChallenge(login(code))
        assertThat(login(totp(seed, step + 1)).statusCode()).isEqualTo(200)

        val concurrent = simultaneously(listOf({ login(recovery.first()) }, { login(recovery.first().uppercase()) }))
        assertThat(concurrent.map { it.statusCode() }).containsExactlyInAnyOrder(200, 401)
        assertChallenge(factor("disable", recovery.first()))
        val rotated = factor("recovery-codes", recovery[1])
        assertThat(rotated.statusCode()).isEqualTo(200)
        assertTokenResponseIsNotCacheable(rotated)
        assertChallenge(login(recovery[2]))
        val replacement = objectMapper.readTree(rotated.body()).path("recoveryCodes").path(0).stringValue()
        assertThat(factor("disable", replacement).statusCode()).isEqualTo(204)
        assertThat(enabled()).isFalse()
        assertThat(login().statusCode()).isEqualTo(200)
        assertFactorErased(accountId)
    }

    @Test
    fun `failed second-factor proofs stay rate limited and deletion consumes proof and purges factors atomically`() {
        val email = "factor-delete-${UUID.randomUUID()}@example.ru"
        val password = "FactorPassword-${UUID.randomUUID()}"
        registerAndConfirm(email, password)
        val login = post("/v1/auth/email/login", EmailLoginRequest(email, password, "factor-delete-test"))
        val owner = objectMapper.readTree(login.body())
        val accountId = UUID.fromString(owner.path("user").path("id").stringValue())
        val headers = mapOf("Authorization" to "Bearer ${owner.path("accessToken").stringValue()}")
        val auth = mapOf("currentPassword" to password)
        fun setup(): String {
            val result = post("/v1/auth/two-factor/setup", auth, headers)
            val seed = Base32.decode(objectMapper.readTree(result.body()).path("secret").stringValue())
            return totp(seed, currentTotpStep())
        }
        fun confirm(code: String) = post(
            "/v1/auth/two-factor/confirm", auth + ("secondFactor" to code), headers,
        )
        val expired = setup()
        jdbc.update("UPDATE account_second_factors SET expires_at = now() - interval '1 second' WHERE account_id = ?", accountId)
        assertThat(confirm(expired).statusCode()).isEqualTo(401)
        val confirmed = confirm(setup())
        assertThat(confirmed.statusCode()).isEqualTo(200)
        val recovery = objectMapper.readTree(confirmed.body()).path("recoveryCodes").path(0).stringValue()
        repeat(6) { assertThat(confirm(expired).statusCode()).isEqualTo(401) }
        assertThat(confirm(expired).statusCode()).isEqualTo(429)

        val deletePath = "/v1/auth/account-deletion-requests"
        val deletionHeaders = headers + ("Idempotency-Key" to UUID.randomUUID().toString())
        assertThat(post(deletePath, auth, deletionHeaders).statusCode()).isEqualTo(401)
        val accepted = post(deletePath, auth + ("secondFactor" to recovery), deletionHeaders)
        assertThat(accepted.statusCode()).isEqualTo(202)
        assertFactorErased(accountId)
    }

    private fun currentTotpStep(): Long = requireNotNull(
        jdbc.queryForObject("SELECT floor(extract(epoch FROM clock_timestamp()) / 30)::bigint", Long::class.java),
    )

    private fun assertFactorErased(accountId: UUID) {
        for (table in listOf("account_second_factors", "account_recovery_codes")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM $table WHERE account_id = ?", Int::class.java, accountId))
                .isZero()
        }
    }

    @Test
    fun `a live domain switch affects only admission and never breaks a prior retry or login`() {
        val email = "live-${UUID.randomUUID()}@example.com"
        val password = "synthetic-password"
        fun config() = objectMapper.readTree(get("/v1/auth/config").body()).required("russianDomainsOnly").booleanValue()
        fun register(body: EmailRegistrationRequest) = post("/v1/auth/email/register", body)
        fun signup(domain: String) = post("/v1/auth/email/signup/start", mapOf("email" to "new-${UUID.randomUUID()}@$domain"))
        assertThat(config()).isFalse()
        registerAndConfirm(email, password)
        val pending = EmailRegistrationRequest(UUID.randomUUID(), "pending-$email", password, registrationProof())
        assertThat(register(pending).statusCode()).isEqualTo(202)
        try {
            jdbc.update("UPDATE identity_runtime_config SET russian_domains_only = true")
            assertThat(config()).isTrue()
            assertThat(signup("example.com").statusCode()).isEqualTo(400)
            assertThat(signup("пример.рф").statusCode()).isEqualTo(202)
            assertThat(signup("example.ru").statusCode()).isEqualTo(202)
            assertThat(register(pending).statusCode()).isEqualTo(202)
            assertThat(register(pending.copy(registrationAttemptId = UUID.randomUUID())).statusCode()).isEqualTo(400)
            assertThat(post("/v1/auth/email/login", EmailLoginRequest(email, password)).statusCode()).isEqualTo(200)
            assertThat(post("/v1/auth/password/reset/start", mapOf("email" to email)).statusCode()).isEqualTo(202)
        } finally {
            jdbc.update("UPDATE identity_runtime_config SET russian_domains_only = false")
        }
        assertThat(config()).isFalse()
        assertThat(signup("example.org").statusCode()).isEqualTo(202)
    }

    @Test
    fun `revoked sessions cannot distinguish right and wrong passwords in settings or factor management`() {
        val email = "revoked-${UUID.randomUUID()}@example.com"
        val password = "synthetic-password"
        registerAndConfirm(email, password)
        val login = post("/v1/auth/email/login", EmailLoginRequest(email, password))
        val token = objectMapper.readTree(login.body()).required("accessToken").stringValue()
        val headers = mapOf("Authorization" to "Bearer $token")
        val revoke = "/v1/auth/sessions/revoke"
        assertThat(post(revoke, mapOf("all" to true, "currentPassword" to password), headers).statusCode()).isEqualTo(204)
        val responses = listOf("incorrect-password", password).flatMap { current ->
            val proof = mapOf("currentPassword" to current)
            listOf(
                post(revoke, proof + ("all" to true), headers),
                post("/v1/auth/password/change", proof + ("newPassword" to "replacement-password"), headers),
                post("/v1/auth/two-factor/setup", proof, headers),
            )
        }
        assertThat(responses.map { it.statusCode() }).containsOnly(401)
        assertThat(responses.map { objectMapper.readTree(it.body()).required("code").stringValue() })
            .containsOnly("INVALID_ACCESS_TOKEN")
        assertThat(attempts("settings:account:")).isEqualTo(1) // Only the original successful revocation.
        assertThat(attempts("factor:account:")).isZero()
    }

    @Test
    fun `revoked sessions cannot spend the live owner's email change or deletion quota`() {
        val email = "quota-${UUID.randomUUID()}@example.com"
        val password = "synthetic-password"
        registerAndConfirm(email, password)
        fun login(): Map<String, String> {
            val result = post("/v1/auth/email/login", EmailLoginRequest(email, password))
            return mapOf("Authorization" to "Bearer " + objectMapper.readTree(result.body()).required("accessToken").stringValue())
        }
        val revoked = login()
        val proof = mapOf("currentPassword" to password)
        assertThat(post("/v1/auth/sessions/revoke", proof + ("all" to true), revoked).statusCode()).isEqualTo(204)
        val active = login()
        val change = "/v1/auth/email/change/start"
        val request = proof + ("email" to "new-$email")
        repeat(10) {
            val result = post(change, request, revoked)
            assertThat(result.statusCode()).isEqualTo(401)
            assertThat(objectMapper.readTree(result.body()).required("code").stringValue()).isEqualTo("INVALID_ACCESS_TOKEN")
        }
        assertThat(post(change, request, active).statusCode()).isEqualTo(202)
        assertThat(attempts("email-action:ip:")).isEqualTo(11)
        assertThat(attempts("email-action:owner:")).isEqualTo(1)

        fun delete(headers: Map<String, String>) = post(
            "/v1/auth/account-deletion-requests", proof, headers + ("Idempotency-Key" to UUID.randomUUID().toString()),
        )
        repeat(10) {
            val result = delete(revoked)
            assertThat(result.statusCode()).isEqualTo(401)
            assertThat(objectMapper.readTree(result.body()).required("code").stringValue()).isEqualTo("INVALID_ACCESS_TOKEN")
        }
        val accepted = delete(active)
        assertThat(accepted.statusCode()).isEqualTo(202)
        assertThat(attempts("account-deletion:ip:")).isEqualTo(11)
        assertThat(attempts("account-deletion:account:")).isEqualTo(1)
        assertThat(delete(active).body()).isEqualTo(accepted.body())
        assertThat(attempts("account-deletion:account:")).isEqualTo(2)
    }

    @Test
    fun `session revocation rejects non boolean all without retiring either device`() {
        val email = "strict-${UUID.randomUUID()}@example.com"
        val password = "synthetic-password"
        registerAndConfirm(email, password)
        fun login(device: String): String {
            val response = post("/v1/auth/email/login", EmailLoginRequest(email, password, device))
            return objectMapper.readTree(response.body()).required("accessToken").stringValue()
        }
        val desktop = login("desktop")
        val phone = login("phone")
        val headers = mapOf("Authorization" to "Bearer $desktop")
        val target = objectMapper.readTree(get("/v1/auth/sessions", desktop).body()).required("sessions")[1]
            .required("id").stringValue()
        val revoke = "/v1/auth/sessions/revoke"
        val proof = mapOf("currentPassword" to password)
        for (invalid in listOf(1, -1, 0, "true", "false", "", "  ", 1.0, listOf(true), mapOf("value" to true))) {
            val input = proof + ("all" to invalid)
            for (body in listOf(input, input + ("sessionId" to target))) {
                assertThat(post(revoke, body, headers).statusCode()).describedAs("all=%s", invalid).isEqualTo(400)
            }
        }
        val explicitNull = """{"currentPassword":"$password","sessionId":"$target","all":null}"""
        assertThat(postRaw(revoke, explicitNull, headers).statusCode()).isEqualTo(400)
        assertThat(get("/v1/auth/account", desktop).statusCode()).isEqualTo(200)
        assertThat(get("/v1/auth/account", phone).statusCode()).isEqualTo(200)
        assertThat(post(revoke, proof + ("sessionId" to target) + ("all" to false), headers).statusCode()).isEqualTo(204)
        assertThat(get("/v1/auth/account", desktop).statusCode()).isEqualTo(200)
        assertThat(get("/v1/auth/account", phone).statusCode()).isEqualTo(401)
    }

    @Test
    fun `settings charge each decoded IP request once even when the target or new password is invalid`() {
        val email = "budget-${UUID.randomUUID()}@example.com"
        val password = "synthetic-password"
        registerAndConfirm(email, password)
        val login = post("/v1/auth/email/login", EmailLoginRequest(email, password))
        val token = objectMapper.readTree(login.body()).required("accessToken").stringValue()
        val headers = mapOf("Authorization" to "Bearer $token")
        val proof = mapOf("currentPassword" to password)
        val revoke = "/v1/auth/sessions/revoke"
        val change = "/v1/auth/password/change"
        assertThat(post(change, proof + ("newPassword" to password), headers).statusCode()).isEqualTo(400)
        assertThat(post(revoke, proof, headers).statusCode()).isEqualTo(400)
        assertThat(post(revoke, proof + ("all" to true) + ("sessionId" to UUID.randomUUID()), headers)
            .statusCode()).isEqualTo(400)
        assertThat(attempts("settings:ip:")).isEqualTo(3)
        assertThat(post(revoke, proof + ("sessionId" to UUID.randomUUID()), headers).statusCode()).isEqualTo(204)
        assertThat(post(change, proof + ("newPassword" to "replacement-password"), headers).statusCode()).isEqualTo(204)
        assertThat(attempts("settings:ip:")).isEqualTo(5)
    }

    @Test
    fun `session management is owner scoped and a changed password retires every old session`() {
        val email = "session-${UUID.randomUUID()}@example.com"
        val other = "other-$email"
        val password = "synthetic-password"
        val replacement = "replacement-password"
        registerAndConfirm(email, password)
        registerAndConfirm(other, password)
        fun login(user: String, device: String, secret: String = password) =
            post("/v1/auth/email/login", EmailLoginRequest(user, secret, device))
        fun access(response: HttpResponse<String>): String {
            assertThat(response.statusCode()).isEqualTo(200)
            return objectMapper.readTree(response.body()).required("accessToken").stringValue()
        }
        val computer = access(login(email, "computer"))
        val phone = access(login(email, "phone"))
        val foreign = access(login(other, "phone"))
        val headers = mapOf("Authorization" to "Bearer $computer")
        fun sessions(token: String) = objectMapper.readTree(get("/v1/auth/sessions", token).body()).required("sessions")
        fun account(token: String) = get("/v1/auth/account", token)
        fun revoke(target: String) = post("/v1/auth/sessions/revoke",
            mapOf("sessionId" to target, "currentPassword" to password), headers)
        val mine = sessions(computer)
        assertThat(mine.size()).isEqualTo(2)
        assertThat(mine[0].required("current").booleanValue()).isTrue()
        assertThat(mine[1].required("deviceId").stringValue()).isEqualTo("phone")
        assertThat(get("/v1/auth/account").statusCode()).isEqualTo(401)
        val details = account(computer)
        assertThat(objectMapper.readTree(details.body()).required("email").stringValue()).isEqualTo(email)
        assertThat(details.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store")
        assertThat(revoke(sessions(foreign)[0].required("id").stringValue()).statusCode()).isEqualTo(204)
        assertThat(account(foreign).statusCode()).isEqualTo(200)
        assertThat(revoke(mine[1].required("id").stringValue()).statusCode()).isEqualTo(204)
        assertThat(account(phone).statusCode()).isEqualTo(401)
        assertThat(sessions(computer).size()).isEqualTo(1)
        val another = access(login(email, "tablet"))
        fun change(old: String) = post("/v1/auth/password/change",
            mapOf("currentPassword" to old, "newPassword" to replacement), headers)
        assertThat(change("wrong").statusCode()).isEqualTo(401)
        assertThat(account(another).statusCode()).isEqualTo(200)
        assertThat(change(password).statusCode()).isEqualTo(204)
        assertThat(account(computer).statusCode()).isEqualTo(401)
        assertThat(account(another).statusCode()).isEqualTo(401)
        assertThat(login(email, "stale").statusCode()).isEqualTo(401)
        val fresh = access(login(email, "fresh", replacement))
        val freshPhone = access(login(email, "fresh-phone", replacement))
        assertThat(post("/v1/auth/sessions/revoke", mapOf("all" to true, "currentPassword" to replacement),
            mapOf("Authorization" to "Bearer $fresh")).statusCode()).isEqualTo(204)
        assertThat(account(fresh).statusCode()).isEqualTo(401)
        assertThat(account(freshPhone).statusCode()).isEqualTo(401)
        assertThat(account(foreign).statusCode()).isEqualTo(200)
    }

    @Test
    fun `a lost deletion response is recoverable after logout only with the precommitted status secret`() {
        val email = "receipt-${UUID.randomUUID()}@example.org"
        val password = "synthetic-password"
        registerAndConfirm(email, password)
        val login = post("/v1/auth/email/login", EmailLoginRequest(email, password))
        val access = objectMapper.readTree(login.body()).required("accessToken").stringValue()
        val secret = registrationProof()
        fun lookup(value: String) = post("/v1/auth/account-deletion-status", mapOf("statusSecret" to value))
        assertThat(lookup(secret).statusCode()).isEqualTo(404)
        val response = post("/v1/auth/account-deletion-requests",
            mapOf("currentPassword" to password, "statusSecret" to secret),
            mapOf("Authorization" to "Bearer $access", "Idempotency-Key" to UUID.randomUUID().toString()))
        assertThat(response.statusCode()).isEqualTo(202)
        assertThat(get("/v1/auth/account", access).statusCode()).isEqualTo(401)
        assertThat(objectMapper.readTree(response.body()).required("statusAvailable").booleanValue()).isTrue()
        fun repeatFromDevice(value: String): Boolean {
            val result = post("/v1/auth/account-deletion-requests",
                mapOf("currentPassword" to password, "statusSecret" to value),
                mapOf("Authorization" to "Bearer $access", "Idempotency-Key" to UUID.randomUUID().toString()))
            assertThat(result.statusCode()).isEqualTo(202)
            return objectMapper.readTree(result.body()).required("statusAvailable").booleanValue()
        }
        val foreignSecret = registrationProof()
        assertThat(repeatFromDevice(foreignSecret)).isFalse()
        assertThat(lookup(foreignSecret).statusCode()).isEqualTo(404)
        assertThat(repeatFromDevice(secret)).isTrue()
        val restored = lookup(secret)
        assertThat(restored.statusCode()).isEqualTo(200)
        assertThat(restored.body()).doesNotContain(secret, email, password)
        val body = objectMapper.readTree(restored.body())
        assertThat(body.required("deletionRequestId")).isEqualTo(objectMapper.readTree(response.body()).required("deletionRequestId"))
        assertThat(body.required("status").stringValue()).isEqualTo("DELETION_PENDING")
        assertThat(lookup(registrationProof()).statusCode()).isEqualTo(404)
        assertThat(lookup("invalid").statusCode()).isEqualTo(400)
    }

    @Test
    fun `email first registration works on a fresh client once and never authenticates the initiator`() {
        val email = "signup-${UUID.randomUUID()}@example.ru"
        val password = "Mailbox-holding-client-984"
        val firstPassword = "Prior-unverified-registration-762"
        val legacy = UUID.randomUUID()
        val legacyProof = registrationProof()
        assertThat(post("/v1/auth/email/register", EmailRegistrationRequest(
            legacy, email, firstPassword, legacyProof, "ru",
        )).statusCode()).isEqualTo(202)
        val legacyToken = latestVerificationToken(legacy)
        val signup = "/v1/auth/email/signup"
        val proof = mailProof(signup, email, "signup")
        assertThat(post("$signup/start", mapOf("email" to email)).statusCode()).isEqualTo(429)
        assertThat(jdbc.queryForObject("SELECT count(*) FROM email_credentials WHERE email = ?", Int::class.java, email))
            .isZero()
        val body = proof + ("newPassword" to password)
        assertThat(post("/v1/auth/password/reset/complete", body).statusCode()).isEqualTo(400)
        val completed = simultaneously(List(2) { { post("$signup/complete", body) } })
        assertThat(completed.map { it.statusCode() }).containsExactlyInAnyOrder(204, 400)
        assertThat(completed.single { it.statusCode() == 204 }.body()).isEmpty()
        assertThat(post("$signup/complete", body).statusCode()).isEqualTo(400)
        assertThat(post("/v1/auth/email/verification/confirm", EmailVerificationConfirmRequest(
            legacyToken, legacyProof,
        )).statusCode()).isEqualTo(400)
        assertThat(jdbc.queryForObject(
            """SELECT count(*) FROM refresh_families f JOIN email_credentials e ON e.account_id = f.account_id
                WHERE e.email = ?""", Int::class.java, email,
        )).isZero()
        assertThat(jdbc.queryForObject(
            """SELECT payload->'accountMetadata'->>'locale' FROM outbox_events o
                JOIN email_credentials e ON e.account_id::text = o.aggregate_id
                WHERE e.email = ? AND event_type = 'account.activated'""", String::class.java, email,
        )).isEqualTo("en-GB")
        assertThat(jdbc.queryForObject(
            "SELECT count(*) FROM identity_email_dispatches WHERE event_id = ?",
            Int::class.java, UUID.fromString(proof.getValue("challengeId")),
        )).isOne()
        assertThat(post("/v1/auth/email/login", mapOf("email" to email, "password" to firstPassword)).statusCode()).isEqualTo(401)
        assertThat(post("/v1/auth/email/login", mapOf("email" to email, "password" to password)).statusCode()).isEqualTo(200)
    }

    @Test
    fun `five independent failed guesses exhaust a mailbox code even across clients and expired codes fail closed`() {
        val path = "/v1/auth/email/signup"
        val email = "guesses-${UUID.randomUUID()}@example.ru"
        val proof = mailProof(path, email, "signup") + ("newPassword" to "New-Strong-Password-298")
        val wrongCode = if (proof["code"] == "000000") "000001" else "000000"
        repeat(5) {
            assertThat(post("$path/complete", proof + ("code" to wrongCode)).statusCode()).isEqualTo(400)
        }
        assertThat(post("$path/complete", proof).statusCode()).isEqualTo(400)
        assertThat(jdbc.queryForObject(
            "SELECT attempts FROM identity_email_challenges WHERE id = ?", Int::class.java, UUID.fromString(proof.getValue("challengeId")),
        )).isEqualTo(5)
        val expired = mailProof(path, "expired-$email", "signup") + ("newPassword" to "New-Strong-Password-297")
        jdbc.update("""UPDATE identity_email_challenges SET issued_at = issued_at - interval '16 minutes',
            expires_at = expires_at - interval '16 minutes' WHERE id = ?""", UUID.fromString(expired.getValue("challengeId")))
        assertThat(post("$path/complete", expired).statusCode()).isEqualTo(400)
    }

    @Test
    fun `reset and email change revoke all sessions and bind codes to a single owner and credential generation`() {
        val email = "reset-${UUID.randomUUID()}@example.ru"
        val changed = "changed-$email"
        val password = "Test-Owner-Password-783"
        val replacement = "Test-Changed-Password-923"
        val reset = "/v1/auth/password/reset"
        val change = "/v1/auth/email/change"
        fun login(address: String, secret: String) = post(
            "/v1/auth/email/login", mapOf("email" to address, "password" to secret),
        )
        fun bearer(address: String, secret: String): Map<String, String> {
            val result = login(address, secret)
            assertThat(result.statusCode()).isEqualTo(200)
            return mapOf("Authorization" to "Bearer " + objectMapper.readTree(result.body()).path("accessToken").stringValue())
        }
        fun activeFamilies(address: String) = jdbc.queryForObject(
            """SELECT count(*) FROM refresh_families f JOIN email_credentials e ON f.account_id = e.account_id
                WHERE e.email = ? AND f.status = 'ACTIVE'""", Int::class.java, address,
        )
        val absent = post("$reset/start", mapOf("email" to "absent-$email"))
        assertThat(absent.statusCode()).isEqualTo(202)
        val absentId = UUID.fromString(objectMapper.readTree(absent.body()).path("challengeId").stringValue())
        assertThat(jdbc.queryForObject(
            "SELECT count(*) FROM outbox_events WHERE event_id = ?", Int::class.java, absentId,
        )).isZero()
        registerAndConfirm(email, password)
        val initial = bearer(email, password)
        bearer(email, password)
        assertThat(activeFamilies(email)).isEqualTo(2)
        val stale = mailProof(change, "stale-$email", "change", initial, password)
        val resetBody = mailProof(reset, email, "reset") + ("newPassword" to replacement)
        assertThat(post("$reset/complete", resetBody).statusCode()).isEqualTo(204)
        assertThat(post("$reset/complete", resetBody).statusCode()).isEqualTo(400)
        assertThat(activeFamilies(email)).isZero()
        assertThat(login(email, password).statusCode()).isEqualTo(401)
        val renewed = bearer(email, replacement)
        assertThat(post("$change/complete", stale, renewed).statusCode()).isEqualTo(400)
        assertThat(post("$change/start", mapOf("email" to changed, "currentPassword" to password), renewed)
            .statusCode()).isEqualTo(401)
        val update = mailProof(change, changed, "change", renewed, replacement)
        val wrongCode = if (update["code"] == "000000") "000001" else "000000"
        assertThat(post("$change/complete", update - "code", renewed).statusCode()).isEqualTo(400)
        repeat(4) {
            assertThat(post("$change/complete", update + ("code" to wrongCode), renewed).statusCode()).isEqualTo(400)
        }
        assertThat(activeFamilies(email)).isEqualTo(1)
        assertThat(activeFamilies(changed)).isZero()
        val other = "other-$email"
        registerAndConfirm(other, password)
        assertThat(post("$change/complete", update, bearer(other, password)).statusCode()).isEqualTo(400)
        assertThat(post("$change/complete", update, initial).statusCode()).isEqualTo(401)
        // The last attempt belongs to the owner. An unrelated or revoked session must not spend it.
        assertThat(jdbc.queryForObject(
            "SELECT attempts FROM identity_email_challenges WHERE id = ?",
            Int::class.java, UUID.fromString(update.getValue("challengeId")),
        )).isEqualTo(4)
        assertThat(post("$change/complete", update, renewed).statusCode()).isEqualTo(204)
        assertThat(activeFamilies(changed)).isZero()
        assertThat(login(email, replacement).statusCode()).isEqualTo(401)
        val afterChange = bearer(changed, replacement)
        assertThat(post("$change/complete", update, afterChange).statusCode()).isEqualTo(400)
        val notices = jdbc.query(
            """SELECT payload->>'encryptedPayload' FROM outbox_events o
                JOIN identity_email_dispatches d USING(event_id)
                JOIN email_credentials e ON e.account_id = d.account_id WHERE e.email = ?""",
            { result, _ -> decryptedAction(result.getString(1)) }, changed,
        )
        for (action in listOf("password_changed", "email_changed")) {
            val notice = notices.single { it.path("action").stringValue() == action }
            assertThat(notice.path("recipientEmail").stringValue()).isEqualTo(email)
            assertThat(notice.hasNonNull("code")).isFalse()
        }
        assertThat(notices.count { it.path("action").stringValue() == "login" }).isEqualTo(4)
    }

    @Test
    fun `authenticator enrollment cancels unprotected email changes and requires a fresh proof for reset`() {
        val email = "protected-${UUID.randomUUID()}@example.ru"
        val password = "Protected-Password-215"
        registerAndConfirm(email, password)
        val login = post("/v1/auth/email/login", EmailLoginRequest(email, password, "protected-actions"))
        val token = objectMapper.readTree(login.body()).path("accessToken").stringValue()
        val headers = mapOf("Authorization" to "Bearer $token")
        val auth = mapOf("currentPassword" to password)
        val change = "/v1/auth/email/change"
        val before = mailProof(change, "old-$email", "change", headers, password)
        val reset = "/v1/auth/password/reset"
        val proof = mailProof(reset, email, "reset") + ("newPassword" to "Changed-$password")
        val setup = post("/v1/auth/two-factor/setup", auth, headers)
        val seed = Base32.decode(objectMapper.readTree(setup.body()).path("secret").stringValue())
        val factor = totp(seed, currentTotpStep())
        val confirmed = post("/v1/auth/two-factor/confirm", auth + ("secondFactor" to factor), headers)
        val codes = objectMapper.readTree(confirmed.body()).path("recoveryCodes")
        val recovery = codes.path(0).stringValue()
        assertThat(post("$change/complete", before, headers).statusCode()).isEqualTo(400)
        val changeBody = auth + ("email" to "new-$email")
        assertThat(post("$change/start", changeBody, headers).statusCode()).isEqualTo(401)
        val missing = post("$reset/complete", proof)
        assertThat(missing.statusCode()).isEqualTo(401)
        assertThat(objectMapper.readTree(missing.body()).path("code").stringValue()).isEqualTo("SECOND_FACTOR_REQUIRED")
        assertThat(post("$reset/complete", proof + ("secondFactor" to factor)).statusCode()).isEqualTo(401)
        assertThat(jdbc.queryForObject(
            "SELECT attempts FROM identity_email_challenges WHERE id = ?", Int::class.java, UUID.fromString(proof.getValue("challengeId")),
        )).isEqualTo(2)
        assertThat(post("$reset/complete", proof + ("secondFactor" to recovery)).statusCode()).isEqualTo(204)
        assertThat(post("/v1/auth/email/login", EmailLoginRequest(
            email, "Changed-$password", "retry", secondFactor = recovery,
        )).statusCode()).isEqualTo(401)

        val signedIn = post("/v1/auth/email/login", EmailLoginRequest(
            email, "Changed-$password", "renewed", secondFactor = codes.path(1).stringValue(),
        ))
        assertThat(signedIn.statusCode()).isEqualTo(200)
        val renewed = mapOf("Authorization" to "Bearer " + objectMapper.readTree(signedIn.body()).path("accessToken").stringValue())
        val changed = "new-$email"
        val update = mailProof(change, changed, "change", renewed, "Changed-$password", codes.path(2).stringValue())
        assertThat(post("$change/complete", update - "code", renewed).statusCode()).isEqualTo(400)
        assertThat(post("$change/complete", update, renewed).statusCode()).isEqualTo(204)
        val challenged = post("/v1/auth/email/login", EmailLoginRequest(changed, "Changed-$password", "next"))
        assertThat(challenged.statusCode()).isEqualTo(401)
        assertThat(objectMapper.readTree(challenged.body()).path("code").stringValue()).isEqualTo("SECOND_FACTOR_REQUIRED")
    }

    private fun mailProof(
        path: String,
        email: String,
        action: String,
        headers: Map<String, String> = emptyMap(),
        password: String? = null,
        secondFactor: String? = null,
    ): Map<String, String> {
        val body = mutableMapOf("email" to email, "locale" to "en-GB")
        if (secondFactor != null) body["secondFactor"] = secondFactor
        if (password != null) body["currentPassword"] = password
        val response = post("$path/start", body, headers)
        assertThat(response.statusCode()).isEqualTo(202)
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store")
        val receipt = objectMapper.readTree(response.body())
        assertThat(receipt.size()).isEqualTo(2)
        val id = receipt.path("challengeId").stringValue()
        val payload = requireNotNull(jdbc.queryForObject(
            """SELECT payload::text FROM outbox_events WHERE event_type = 'notification.email.requested'
                AND event_id = ? AND aggregate_type = 'email_action' AND aggregate_id = ?""",
            String::class.java, UUID.fromString(id), id,
        ))
        assertThat(payload).doesNotContain(email, "recipientEmail", "registrationProof")
        val delivery = decryptedAction(objectMapper.readTree(payload).path("encryptedPayload").stringValue())
        assertThat(delivery.path("recipientEmail").stringValue()).isEqualTo(email)
        assertThat(delivery.path("action").stringValue()).isEqualTo(action)
        assertThat(delivery.path("registrationAttemptId").stringValue()).isEqualTo(id)
        assertThat(Instant.parse(delivery.path("expiresAt").stringValue()))
            .isEqualTo(Instant.parse(receipt.path("expiresAt").stringValue()))
        val code = delivery.path("code").stringValue()
        assertThat(code).matches("[0-9]{6}")
        return mapOf("challengeId" to id, "code" to code)
    }

    private fun decryptedAction(compact: String): tools.jackson.databind.JsonNode {
        val jwe = JWEObject.parse(compact).apply { decrypt(RSADecrypter(notificationPrivateKey)) }
        return objectMapper.readTree(jwe.payload.toString())
    }

    private fun registerAndConfirm(email: String, password: String) {
        val registrationProof = registrationProof()
        val registrationAttemptId = UUID.randomUUID()
        assertThat(
            post(
                "/v1/auth/email/register",
                EmailRegistrationRequest(registrationAttemptId, email, password, registrationProof, "ru-RU"),
            ).statusCode(),
        ).isEqualTo(HttpStatus.ACCEPTED.value())
        val canonicalEmail = email.lowercase()
        val token = latestVerificationToken(canonicalEmail)
        assertThat(
            post(
                "/v1/auth/email/verification/confirm",
                EmailVerificationConfirmRequest(token, registrationProof),
            ).statusCode(),
        ).isEqualTo(HttpStatus.NO_CONTENT.value())
    }

    private fun registrationProof(): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(32).also(registrationProofRandom::nextBytes))

    private fun latestVerificationToken(canonicalEmail: String): String {
        val payload = requireNotNull(
            jdbc.queryForObject(
                """
                SELECT o.payload::text
                FROM outbox_events o
                JOIN registration_attempts i ON i.id::text = o.aggregate_id
                WHERE o.event_type = 'notification.email.requested' AND i.email = ?
                ORDER BY o.occurred_at DESC LIMIT 1
                """.trimIndent(),
                String::class.java,
                canonicalEmail,
            ),
        )
        val compact = objectMapper.readTree(payload).path("encryptedPayload").stringValue()
        val jwe = JWEObject.parse(compact).apply { decrypt(RSADecrypter(notificationPrivateKey)) }
        return objectMapper.readTree(jwe.payload.toString()).path("token").stringValue()
    }

    private fun latestVerificationToken(registrationAttemptId: UUID): String {
        val payload = requireNotNull(
            jdbc.queryForObject(
                """
                SELECT payload::text
                FROM outbox_events
                WHERE event_type = 'notification.email.requested' AND aggregate_id = ?
                ORDER BY occurred_at DESC LIMIT 1
                """.trimIndent(),
                String::class.java,
                registrationAttemptId.toString(),
            ),
        )
        val compact = objectMapper.readTree(payload).path("encryptedPayload").stringValue()
        val jwe = JWEObject.parse(compact).apply { decrypt(RSADecrypter(notificationPrivateKey)) }
        return objectMapper.readTree(jwe.payload.toString()).path("token").stringValue()
    }

    private fun assertPublishedEnvelope(accountId: UUID, eventType: String) {
        val eventId = requireNotNull(
            jdbc.queryForObject(
                """
                SELECT event_id FROM outbox_events
                WHERE aggregate_id = ? AND event_type = ? AND published_at IS NOT NULL
                """.trimIndent(),
                UUID::class.java,
                accountId.toString(),
                eventType,
            ),
        )
        Nats.connect("nats://${nats.host}:${nats.getMappedPort(4222)}").use { connection ->
            val stream = connection.getStreamContext("COOKIE_EVENTS")
            val state = stream.streamInfo.streamState
            val message = (state.firstSequence..state.lastSequence).firstNotNullOfOrNull { sequence ->
                runCatching { stream.getMessage(sequence) }.getOrNull()?.takeIf { stored ->
                    objectMapper.readTree(stored.data).path("event_id").stringValue() == eventId.toString()
                }
            }
            assertThat(message).isNotNull
            requireNotNull(message)
            assertThat(message.subject).isEqualTo("cookie.events.$eventType.v1")
            assertThat(requireNotNull(message.headers).getFirst("Nats-Msg-Id")).isEqualTo(eventId.toString())
            val envelope = objectMapper.readTree(message.data)
            assertThat(envelope.path("event_id").stringValue()).isEqualTo(eventId.toString())
            assertThat(envelope.path("occurred_at").stringValue()).isNotBlank()
            assertThat(envelope.path("event_type").stringValue()).isEqualTo(eventType)
            assertThat(envelope.path("aggregate_id").stringValue()).isEqualTo(accountId.toString())
        }
    }

    private fun assertAccessTokenVerifies(rawAccessToken: String, accountId: UUID) {
        val token = SignedJWT.parse(rawAccessToken)
        val jwks = JWKSet.parse(get("/v1/auth/jwks").body())
        val publicKey = requireNotNull(jwks.getKeyByKeyId(token.header.keyID)).toECKey()

        assertThat(token.verify(ECDSAVerifier(publicKey))).isTrue()
        assertThat(token.jwtClaimsSet.subject).isEqualTo(accountId.toString())
        assertThat(token.jwtClaimsSet.issuer).isEqualTo("https://api.cookie.app")
        assertThat(token.jwtClaimsSet.audience).containsExactly("cookie-api")
    }

    private fun assertTokenResponseIsNotCacheable(response: HttpResponse<String>) {
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store")
        assertThat(response.headers().firstValue("Pragma").orElseThrow()).isEqualTo("no-cache")
    }

    private fun lockedUntil(email: String): Instant = requireNotNull(
        jdbc.queryForObject(
            "SELECT locked_until FROM email_credentials WHERE email = ?",
            { result, _ -> result.getTimestamp("locked_until").toInstant() },
            email,
        ),
    )

    private fun attempts(prefix: String) = jdbc.queryForObject(
        "SELECT COALESCE(SUM(attempt_count), 0) FROM rate_limit_buckets WHERE scope_key LIKE ?",
        Int::class.java, "$prefix%",
    )

    private fun post(path: String, body: Any, headers: Map<String, String> = emptyMap()): HttpResponse<String> =
        postRaw(path, objectMapper.writeValueAsString(body), headers)

    private fun postRaw(path: String, body: String, headers: Map<String, String> = emptyMap()): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
            .header("Content-Type", "application/json")
            .apply { headers.forEach(::header) }
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun get(path: String, token: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
            .apply { token?.let { header("Authorization", "Bearer $it") } }.GET().build()
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun <T> simultaneously(actions: List<() -> T>): List<T> {
        require(actions.size > 1) { "Concurrent test requires at least two actions" }
        val executor = Executors.newFixedThreadPool(actions.size)
        val barrier = CyclicBarrier(actions.size + 1)
        val futures = actions.map { action ->
            executor.submit<T> {
                barrier.await(10, TimeUnit.SECONDS)
                action()
            }
        }
        barrier.await(10, TimeUnit.SECONDS)
        return try {
            futures.map { it.get(30, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }
    }

    companion object {
        class NatsContainer(image: String) : GenericContainer<NatsContainer>(image)

        private val notificationPrivateKey = RSAKeyGenerator(2048)
            .keyID("notification-integration")
            .keyUse(KeyUse.ENCRYPTION)
            .algorithm(JWEAlgorithm.RSA_OAEP_256)
            .generate()
        private val registrationProofRandom = SecureRandom()
        private val notificationPublicFile = Files.createTempFile("cookie-notification-public-", ".jwk").also {
            Files.writeString(it, notificationPrivateKey.toPublicJWK().toJSONString())
            it.toFile().deleteOnExit()
        }

        @Container
        @JvmStatic
        val postgres: PostgreSQLContainer = PostgreSQLContainer("postgres:18.6")
            .withDatabaseName("identity")
            .withUsername("identity")
            .withPassword("identity")

        @Container
        @JvmStatic
        val nats: NatsContainer = NatsContainer("nats:2.14.6-alpine")
            .withCommand("-js")
            .withExposedPorts(4222)

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url", postgres::getJdbcUrl)
            registry.add("spring.datasource.username", postgres::getUsername)
            registry.add("spring.datasource.password", postgres::getPassword)
            registry.add("cookie.identity.database.transaction-timeout") { "PT2S" }
            registry.add("cookie.identity.database.lock-timeout") { "PT0.25S" }
            registry.add("cookie.identity.nats-url") { "nats://${nats.host}:${nats.getMappedPort(4222)}" }
            registry.add("cookie.identity.notification-public-key-path") { notificationPublicFile.toString() }
        }
    }
}
