package com.cookie.identity

import com.cookie.identity.client.generated.api.OwnersApi
import com.cookie.identity.client.generated.model.OwnerActivation
import com.cookie.identity.client.generated.model.OwnerActivationProof
import com.cookie.identity.client.generated.model.OwnerActivationStart
import com.cookie.identity.client.generated.model.OwnerLogin
import com.cookie.identity.client.generated.model.OwnerSessionProof
import com.cookie.identity.security.totp
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.assertj.core.api.Assertions.assertThat
import org.bouncycastle.util.encoders.Base32
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientResponseException
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Tag("integration")
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OwnerAuthenticationIntegrationTest {
    @LocalServerPort private var port: Int = 0
    @Autowired private lateinit var db: JdbcTemplate
    private val password = "Synthetic account " + UUID.randomUUID()

    @BeforeEach
    fun reset() {
        db.execute("TRUNCATE admin_owner_sessions, admin_owner_audit, admin_owners, rate_limit_buckets")
    }

    @Test
    fun `only the named workload can activate and consuming the secret grants no access`() {
        val secret = provision()
        val input = OwnerActivationStart(secret, password)
        val api = client()
        listOf(client("web_bff"), client("mobile_bff"), client(audience = "user"),
            client(expiry = -1), client(delegated = true), OwnersApi(url())).forEach { unauthorized ->
            fails(403) { unauthorized.startOwnerActivation(input) }
        }
        fails(400) { api.startOwnerActivation(OwnerActivationStart(secret, "short")) }
        val winner = race { api.startOwnerActivation(input) }
        assertThat(winner.totpUri).startsWith("otpauth://totp/Ritoma%20Admin:")
        fails(401) { api.startOwnerActivation(input) }
        fails(401) { api.loginOwner(OwnerLogin("owner1", password, code(winner))) }
        val proof = OwnerActivationProof(winner.activationId, priorCode(winner))
        race { api.confirmOwnerActivation(proof) }
        assertThat(count("admin_owner_sessions")).isZero()
        fails(401) { api.loginOwner(OwnerLogin("owner1", password, proof.code)) }
        val credential = OwnerLogin("owner1", password, code(winner))
        fails(401) { api.loginOwner(OwnerLogin("owner1", password + "x", credential.code)) }
        fails(401) { api.loginOwner(OwnerLogin("owner2", password, credential.code)) }
        val session = race { api.loginOwner(credential) }
        val proofOfSession = OwnerSessionProof(session.sessionToken)
        assertThat(api.checkOwnerSession(proofOfSession).ownerId).isEqualTo(session.ownerId)
        fails(401) { api.checkOwnerSession(OwnerSessionProof(secret)) }
        assertThat(count("admin_owner_sessions")).isOne()
        fails(403) { client("web_bff").checkOwnerSession(proofOfSession) }
        api.logoutOwner(proofOfSession)
        api.logoutOwner(proofOfSession)
        fails(401) { api.checkOwnerSession(proofOfSession) }
        assertThat(count("admin_owner_sessions")).isZero()
        assertThat(count("accounts")).isZero()
        assertThat(db.queryForList(
            "SELECT action FROM admin_owner_audit WHERE owner_id = ? ORDER BY occurred_at",
            String::class.java, session.ownerId,
        )).containsSubsequence("create", "start", "confirm", "login_denied", "login", "logout")
    }

    @Test
    fun `two slots are independent and recovery invalidates sessions and pending setup`() {
        val api = client()
        val a = activate(api, 1)
        val b = activate(api, 2)
        assertThrows<DataAccessException> { provision(3) }
        assertThrows<DataAccessException> { provision(1) }
        val tokenA = OwnerSessionProof(a.sessionToken)
        val tokenB = OwnerSessionProof(b.sessionToken)
        val fresh = provision(1, "recover")
        fails(401) { api.checkOwnerSession(tokenA) }
        val oldSetup = api.startOwnerActivation(OwnerActivationStart(fresh, password))
        val next = provision(1, "recover")
        fails(401) { api.confirmOwnerActivation(OwnerActivationProof(oldSetup.activationId, code(oldSetup))) }
        val replacement = activate(api, 1, next)
        assertThat(replacement.ownerId).isEqualTo(a.ownerId)
        db.queryForObject("SELECT provision_owner('disable', 1, 'owner1', NULL)", UUID::class.java)
        fails(401) { api.checkOwnerSession(OwnerSessionProof(replacement.sessionToken)) }
        assertThat(api.checkOwnerSession(tokenB).ownerId).isEqualTo(b.ownerId)
        db.update("UPDATE admin_owner_sessions SET expires_at = clock_timestamp() WHERE owner_id = ?", b.ownerId)
        fails(401) { api.checkOwnerSession(tokenB) }
    }

    @Test
    fun `logout revokes only the target session of a single owner`() {
        val api = client()
        val setup = api.startOwnerActivation(OwnerActivationStart(provision(), password))
        api.confirmOwnerActivation(OwnerActivationProof(setup.activationId, priorCode(setup)))
        val first = OwnerSessionProof(api.loginOwner(OwnerLogin("owner1", password, code(setup))).sessionToken)
        val second = OwnerSessionProof(api.loginOwner(OwnerLogin("owner1", password, code(setup, 1))).sessionToken)
        assertThat(count("admin_owner_sessions")).isEqualTo(2)
        api.logoutOwner(first)
        fails(401) { api.checkOwnerSession(first) }
        api.checkOwnerSession(second)
        assertThat(count("admin_owner_sessions")).isOne()
    }

    @Test
    fun `activation expires and the attempt budget survives a rejected confirmation`() {
        val api = client()
        val expired = provision()
        db.update("UPDATE admin_owners SET deadline = clock_timestamp()")
        fails(401) { api.startOwnerActivation(OwnerActivationStart(expired, password)) }
        val setup = api.startOwnerActivation(OwnerActivationStart(provision(1, "recover"), password))
        db.update("UPDATE admin_owners SET deadline = clock_timestamp()")
        val proof = OwnerActivationProof(setup.activationId, code(setup))
        repeat(5) { fails(401) { api.confirmOwnerActivation(proof) } }
        fails(429) { api.confirmOwnerActivation(proof) }
        assertThat(count("admin_owner_sessions")).isZero()
    }

    private fun activate(api: OwnersApi, slot: Int, secret: String = provision(slot)):
        com.cookie.identity.client.generated.model.OwnerLoginResult {
        val start = api.startOwnerActivationWithHttpInfo(OwnerActivationStart(secret, password))
        assertThat(start.headers.cacheControl).contains("no-store")
        val setup = requireNotNull(start.body)
        api.confirmOwnerActivation(OwnerActivationProof(setup.activationId, priorCode(setup)))
        val login = api.loginOwnerWithHttpInfo(OwnerLogin("owner$slot", password, code(setup)))
        assertThat(login.headers.cacheControl).contains("no-store")
        return requireNotNull(login.body)
    }

    private fun count(table: String) = db.queryForObject("SELECT count(*) FROM $table", Int::class.java)

    private fun <T : Any> race(action: () -> T): T {
        val barrier = CyclicBarrier(2)
        val results = Executors.newFixedThreadPool(2).use { pool ->
            List(2) { pool.submit<Result<T>> { barrier.await(10, TimeUnit.SECONDS); runCatching(action) } }
                .map { it.get(30, TimeUnit.SECONDS) }
        }
        val failure = results.single { it.isFailure }.exceptionOrNull() as RestClientResponseException
        assertThat(failure.statusCode.value()).isEqualTo(401)
        return results.single { it.isSuccess }.getOrThrow()
    }

    private fun fails(status: Int, call: () -> Unit) {
        val error = assertThrows<RestClientResponseException> { call() }
        assertThat(error.statusCode.value()).isEqualTo(status)
        if (status == 429) assertThat(error.responseHeaders?.getFirst("Retry-After")?.toLong()).isPositive()
    }

    private fun provision(slot: Int = 1, command: String = "create"): String {
        val secret = randomSecret()
        val verifier = MessageDigest.getInstance("SHA-256").digest(secret.toByteArray())
        db.queryForObject("SELECT provision_owner(?, ?, ?, ?)", UUID::class.java, command, slot, "owner$slot", verifier)
        return secret
    }

    private fun priorCode(setup: OwnerActivation): String {
        // Leave enough margin for both HTTP requests within the acceptance window.
        while (Instant.now().epochSecond % 30 > 24) Thread.sleep(100)
        return code(setup, -1)
    }

    private fun code(setup: OwnerActivation, offset: Long = 0) = totp(
        Base32.decode(setup.totpUri.substringAfter("secret=").substringBefore('&')),
        Instant.now().epochSecond / 30 + offset,
    )

    private fun url() = "http://127.0.0.1:$port"
    private fun client(
        subject: String = "web_bff_admin",
        audience: String = "identity",
        expiry: Long = 240,
        delegated: Boolean = false,
    ): OwnersApi {
        val now = Instant.now()
        val token = SignedJWT(
            JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType("workload+jwt")).keyID(signing.keyID).build(),
            JWTClaimsSet.Builder().subject(subject).audience(audience).issuer(ISSUER)
                .issueTime(Date.from(now.minusSeconds(1))).expirationTime(Date.from(now.plusSeconds(expiry))).build(),
        ).also { it.sign(ECDSASigner(signing)) }.serialize()
        val builder = RestClient.builder().baseUrl(url()).defaultHeader("Authorization", "Bearer $token")
        if (delegated) builder.defaultHeader("X-Cookie-User-Token", "unsupported")
        return OwnersApi(builder.build())
    }

    companion object {
        private const val ISSUER = "https://issuer.example.invalid"
        private val signing = ECKeyGenerator(Curve.P_256).keyID("owner-test").generate()
        private val jwks = Files.createTempFile("owners-test", ".jwks").also {
            Files.writeString(it, JWKSet(signing.toPublicJWK()).toString())
            it.toFile().deleteOnExit()
        }
        private val key = randomSecret()
        private fun randomSecret() = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))

        @Container @JvmStatic
        val postgres: PostgreSQLContainer = PostgreSQLContainer("postgres:18.6").withDatabaseName("identity")

        class Nats(image: String) : GenericContainer<Nats>(image)
        @Container @JvmStatic
        val nats = Nats("nats:2.14.6-alpine").withCommand("-js").withExposedPorts(4222)

        @DynamicPropertySource @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url", postgres::getJdbcUrl)
            registry.add("spring.datasource.username", postgres::getUsername)
            registry.add("spring.datasource.password", postgres::getPassword)
            registry.add("cookie.identity.nats-url") { "nats://${nats.host}:${nats.getMappedPort(4222)}" }
            registry.add("cookie.identity.owner-workload-issuer") { ISSUER }
            registry.add("cookie.identity.owner-workload-jwks-path") { jwks.toString() }
            registry.add("cookie.identity.owner-factor-key") { key }
        }
    }
}
