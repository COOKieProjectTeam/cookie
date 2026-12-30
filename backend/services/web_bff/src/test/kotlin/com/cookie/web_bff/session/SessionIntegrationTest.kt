package com.cookie.web_bff.session

import com.cookie.web_bff.generated.runtime.model.ProbeStatus
import com.cookie.web_bff.generated.browser.model.*
import com.cookie.web_bff.http.BrowserJson
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import org.springframework.mock.env.MockEnvironment
import tools.jackson.databind.json.JsonMapper
import com.cookie.web_bff.runtime.SystemController
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.support.JdbcTransactionManager
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@Tag("integration")
@Testcontainers
class SessionIntegrationTest {
    companion object {
        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:18.6").withUsername("owner").withDatabaseName("web_bff_site")

        private val binding = StoreBinding("site", "https://site.localhost", ByteArray(32) { it.toByte() })
        private val password = randomId()
        private lateinit var connection: DriverManagerDataSource
        private lateinit var sql: JdbcTemplate

        @BeforeAll
        @JvmStatic
        fun migrate() {
            val admin = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
            JdbcTemplate(admin).execute("CREATE ROLE web_bff_app LOGIN PASSWORD '$password'")
            assertTrue(binding.migrate(admin).migrationsExecuted > 0)
            assertEquals(0, binding.migrate(admin).migrationsExecuted)
            connection = DriverManagerDataSource(postgres.jdbcUrl, "web_bff_app", password)
            sql = JdbcTemplate(connection)
        }
    }

    private val secrets = SessionSecrets(ByteArray(32) { it.toByte() }, "site", "https://site.localhost")
    private val identity = StubIdentity()
    private fun store() = SessionStore(sql, JdbcTransactionManager(connection), secrets)
    private fun replica() = SessionService(store(), identity, true)
    private fun SessionService.login(user: String, password: String): String {
        val cookie = login(user, password, anonymousNonce(null))
        store().intents.acknowledge(id(cookie))
        return cookie
    }
    private fun id(cookie: String) = requireNotNull(secrets.hash(cookie))

    @BeforeEach
    fun clean() {
        sql.update("DELETE FROM web_bff.login_intents")
        sql.update("DELETE FROM web_bff.sessions")
    }

    private fun withSite(handler: (HttpExchange) -> Pair<Int, String>, test: (AccountOperations) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        Executors.newVirtualThreadPerTaskExecutor().use { threads ->
            server.executor = threads
            server.createContext("/") { exchange ->
                exchange.use {
                    val (status, json) = handler(it)
                    val data = json.toByteArray()
                    if (status == 204) it.sendResponseHeaders(204, -1) else {
                        it.sendResponseHeaders(status, data.size.toLong())
                        it.responseBody.write(data)
                    }
                }
            }
            server.start()
            try {
                val env = MockEnvironment().apply {
                    setActiveProfiles("test")
                    setProperty("web-bff.identity-origin", "http://127.0.0.1:${server.address.port}")
                    setProperty("web-bff.user-origin", "http://127.0.0.1:${server.address.port}")
                    setProperty("web-bff.issuer", "https://api.cookie.app")
                    setProperty("web-bff.audience", "cookie-api")
                }
                val mapper = JsonMapper.builder().findAndAddModules().also(BrowserJson()::customize).build()
                test(AccountOperations(store(), SiteIdentity(env, mapper)))
            } finally { server.stop(0) }
        }
    }

    private fun liveCookie() = store().create(
        Credentials(randomId(), randomId(), 300, 3600, UUID.randomUUID(), UUID.randomUUID()), java.time.Instant.now(),
    )

    @Test
    fun incompleteRotationDoesNotReplaceRefreshOrRetryKey() {
        val accountId = UUID.fromString("0199f6b6-661f-72e9-ad55-c42f68d233fa")
        val sid = UUID.fromString("0199f6b6-661f-72e9-ad55-c42f68d233fb")
        val cookie = store().create(Credentials(randomId(), randomId(), 300, 3600, accountId, sid), java.time.Instant.now())
        val session = requireNotNull(store().snapshot(cookie))
        sql.update("UPDATE web_bff.sessions SET access_until=now() WHERE session_hash=?", session.hash)
        val key = ECKeyGenerator(Curve.P_256).algorithm(JWSAlgorithm.ES256)
            .keyUse(KeyUse.SIGNATURE).keyID("test").generate()
        val now = java.time.Instant.now()
        val access = SignedJWT(
            JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType("at+jwt")).keyID(key.keyID).build(),
            JWTClaimsSet.Builder().issuer("https://api.cookie.app").audience("cookie-api")
                .subject(session.account.toString()).claim("sid", session.sid.toString())
                .jwtID("0199f6b6-661f-72e9-ad55-c42f68d233fc").issueTime(java.util.Date.from(now))
                .expirationTime(java.util.Date.from(now.plusSeconds(900))).build(),
        ).apply { sign(ECDSASigner(key)) }.serialize()
        val sent = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
        withSite({ exchange ->
            if (exchange.requestURI.path.endsWith("jwks")) 200 to JWKSet(key.toPublicJWK()).toString()
            else {
                sent.add(exchange.requestHeaders.getFirst("Idempotency-Key") to exchange.requestBody.readAllBytes().decodeToString())
                val refresh = if (sent.size == 1) "x" else randomId()
                200 to """{"accessToken":"$access","refreshToken":"$refresh","accessTokenExpiresIn":900,"refreshTokenExpiresIn":3600}"""
            }
        }) { account ->
            fun read() = SessionService(store(), account.site, true).authorized(cookie)
            assertThrows<SessionUnavailable> { read() }
            assertEquals(1, sql.update("UPDATE web_bff.sessions SET retry_at=now() WHERE pending_cipher IS NOT NULL"))
            assertEquals(session.sid, read()?.sid)
            assertEquals(2, sent.size)
            assertTrue(sent[0] == sent[1])
        }
    }

    @Test
    fun demoReplicasCannotAcknowledgeLiveLogoutJobs() {
        val cookie = liveCookie()
        val calls = AtomicInteger()
        withSite({ if (calls.incrementAndGet() == 1) 503 to "{}" else 204 to "" }) { account ->
            SessionService(store(), account.site, true).logout(cookie)
            assertNull(store().snapshot(cookie))
            assertEquals(1, sql.update("UPDATE web_bff.sessions SET retry_at=now() WHERE revoked_at IS NOT NULL"))
            SessionService(store(), DemoIdentity("", secrets), false).maintain()
            SessionService(store(), DemoIdentity(randomId(), secrets), true).maintain()
            assertEquals(1, sql.queryForObject("SELECT count(*) FROM web_bff.sessions WHERE claim_id IS NULL", Int::class.java))
            SessionService(store(), account.site, true).maintain()
            assertEquals(2, calls.get())
            assertEquals(0, sql.queryForObject("SELECT count(*) FROM web_bff.sessions", Int::class.java))
        }
    }

    @Test
    fun logoutAtWrongProviderClosesLocalAccessButLeavesDeliveryToMatchingWorker() {
        val live = liveCookie()
        val demo = replica().login("demo", "test")
        val calls = AtomicInteger()
        withSite({ calls.incrementAndGet(); 204 to "" }) { account ->
            val real = SessionService(store(), account.site, true)
            val disabled = SessionService(store(), DemoIdentity("", secrets), false)
            disabled.logout(live)
            real.logout(demo)
            assertNull(store().snapshot(live))
            assertFalse(replica().current(demo))
            assertEquals(0, calls.get())
            disabled.maintain()
            real.maintain()
            assertEquals(1, calls.get())
            assertEquals(0, sql.queryForObject("SELECT count(*) FROM web_bff.sessions", Int::class.java))
        }
    }

    @Test
    fun singleSessionRevocationAcceptsOmittedOrFalseAndRejectsAmbiguousTargets() {
        val current = requireNotNull(store().snapshot(liveCookie()))
        val other = liveCookie()
        val bodies = java.util.concurrent.CopyOnWriteArrayList<String>()
        withSite({ exchange ->
            bodies.add(exchange.requestBody.readAllBytes().decodeToString())
            204 to ""
        }) { account ->
            for (all in listOf(null, false)) {
                val target = UUID.randomUUID()
                val cookie = store().create(Credentials(randomId(), randomId(), 300, 3600, current.account, target),
                    java.time.Instant.now())
                val json = """{"currentPassword":"test","sessionId":"$target"${if (all == null) "" else ",\"all\":false"}}"""
                account.revoke(current, account.site.mapper.readValue(json, BrowserSessionRevocation::class.java))
                val sent = account.site.mapper.readTree(bodies.last())
                assertEquals(target.toString(), sent.path("sessionId").asString())
                if (all == null) assertFalse(sent.has("all")) else assertFalse(sent.required("all").asBoolean())
                assertNull(store().snapshot(cookie))
            }
            for (invalid in listOf(BrowserSessionRevocation("test", current.sid, true),
                    BrowserSessionRevocation("test", all = false), BrowserSessionRevocation("test"))) {
                assertEquals(400, assertThrows<ApiFailure> { account.revoke(current, invalid) }.status)
            }
            assertEquals(2, bodies.size)
            account.revoke(current, BrowserSessionRevocation("test", all = true))
            assertEquals(3, bodies.size)
            assertNotNull(store().snapshot(other))
        }
    }

    @Test
    fun freshProfileReadUnblocksLowerActualVersionButPreservesMatchingRetry() {
        val session = requireNotNull(store().snapshot(liveCookie()))
        val keys = java.util.concurrent.CopyOnWriteArrayList<String>()
        withSite({ exchange ->
            if (exchange.requestMethod == "GET") 200 to """{"userId":"${session.account}","version":1,"locale":"en"}"""
            else {
                keys.add(exchange.requestHeaders.getFirst("Idempotency-Key"))
                if (keys.size < 3) 503 to "{}" else 200 to """{"userId":"${session.account}","version":2,"locale":"ru"}"""
            }
        }) { account ->
            val other = AccountOperations(store(), account.site)
            assertThrows<SessionUnavailable> { account.locale(session, BrowserLocale(9, "ru")) }
            val patch = BrowserLocale(other.locale(session).version, "ru")
            assertThrows<SessionUnavailable> { other.locale(session, patch) }
            assertEquals(1L, account.locale(session).version)
            assertEquals(2L, account.locale(session, patch).version)
            assertNotEquals(keys[0], keys[1])
            assertEquals(keys[1], keys[2])
        }
    }

    @Test
    fun malformedLocaleSuccessKeepsOriginalKeyAcrossReplicas() {
        val session = requireNotNull(store().snapshot(liveCookie()))
        val keys = java.util.concurrent.CopyOnWriteArrayList<String>()
        val patch = BrowserLocale(1, "ru")
        withSite({ exchange ->
            keys.add(exchange.requestHeaders.getFirst("Idempotency-Key"))
            200 to when (keys.size) {
                1 -> """{"userId":"${session.account}"}"""
                2 -> """{"userId":"${UUID.randomUUID()}","version":2,"locale":"ru"}"""
                3 -> """{"userId":"${session.account}","version":2,"locale":"en"}"""
                4 -> """{"userId":"${session.account}","version":1,"locale":"ru"}"""
                5 -> """{"userId":"${session.account}","version":"2","locale":"ru"}"""
                else -> """{"userId":"${session.account}","version":2,"locale":"ru"}"""
            }
        }) { account ->
            repeat(5) { assertThrows<SessionUnavailable> { account.locale(session, patch) } }
            assertEquals(2L, AccountOperations(store(), account.site).locale(session, patch).version)
            assertEquals(1, keys.distinct().size)
        }
    }

    @Test
    fun rejectedParallelChangePreservesOtherTabAndFactorConfirmationFencesLateReceipts() {
        val auth = requireNotNull(store().snapshot(liveCookie()))
        val blocked = CountDownLatch(1)
        val released = CountDownLatch(1)
        val accepted = UUID.randomUUID()
        val requests = AtomicInteger()
        withSite({ exchange ->
            when {
                exchange.requestURI.path.endsWith("confirm") -> 200 to """{"recoveryCodes":["code"]}"""
                requests.incrementAndGet() == 1 -> {
                    blocked.countDown()
                    check(released.await(8, TimeUnit.SECONDS))
                    401 to """{"code":"INVALID_CREDENTIALS"}"""
                }
                else -> 202 to """{"challengeId":"$accepted","expiresAt":"2099-01-01T00:00:00Z"}"""
            }
        }) { account ->
            val input = BrowserEmailChangeStart("owner@example.ru", randomId())
            Executors.newVirtualThreadPerTaskExecutor().use { pool ->
                val failed = pool.submit<Int> {
                    assertThrows<ApiFailure> { account.startChange(auth, input) }.status
                }
                try {
                    assertTrue(blocked.await(5, TimeUnit.SECONDS))
                    assertEquals(accepted, account.startChange(auth, input).challengeId)
                } finally { released.countDown() }
                assertEquals(401, failed.get())
                assertEquals(accepted, account.pending(auth).challenges.single().challengeId)
                account.confirmFactor(auth, BrowserTwoFactorProof(randomId(), "001234"))
                assertThrows<LoginConflict> { account.startChange(auth, input) }
                assertTrue(account.pending(auth).challenges.isEmpty())
            }
        }
    }

    @Test
    fun explicitDefaultLocaleIsSentWithVersionAndNoProfileFieldsEscape() {
        val cookie = liveCookie()
        val session = requireNotNull(store().snapshot(cookie))
        withSite({ exchange ->
            val request = exchange.requestBody.readAllBytes().decodeToString()
            if (exchange.requestMethod == "PATCH" && exchange.requestURI.path == "/v1/me/profile" &&
                UUID.fromString(exchange.requestHeaders.getFirst("Idempotency-Key")).version() == 4 &&
                request.contains("\"locale\":\"ru\"") && request.contains("\"version\":1")
            ) 200 to """{"userId":"${session.account}","version":2,"locale":"ru","heightCm":177}"""
            else 400 to "{}"
        }) { account ->
            assertEquals(BrowserLocale(2, "ru"), account.locale(session, BrowserLocale(1, "ru")))
        }
    }

    @Test
    fun lostLocaleReplyRetriesAcrossReplicasAndDefiniteReplyRetiresTheKey() {
        val session = requireNotNull(store().snapshot(liveCookie()))
        val keys = java.util.concurrent.CopyOnWriteArrayList<String>()
        val patch = BrowserLocale(1, "ru")
        withSite({ exchange ->
            keys.add(exchange.requestHeaders.getFirst("Idempotency-Key"))
            when (keys.size) {
                1 -> 503 to "{}"
                2 -> 200 to """{"userId":"${session.account}","version":2,"locale":"ru"}"""
                else -> 409 to """{"code":"VERSION_CONFLICT"}"""
            }
        }) { account ->
            assertThrows<SessionUnavailable> { account.locale(session, patch) }
            val other = AccountOperations(store(), account.site)
            assertEquals(2L, other.locale(session, patch).version)
            assertEquals(409, assertThrows<ApiFailure> { account.locale(session, patch) }.status)
            assertEquals(keys[0], keys[1])
            assertNotEquals(keys[1], keys[2])
        }
    }

    @Test
    fun liveProviderFailurePreservesSessionButRevokedFamilyEndsItOnEveryReplica() {
        val cookie = liveCookie()
        val calls = AtomicInteger()
        withSite({
            if (calls.incrementAndGet() == 1) 503 to "{}" else 401 to """{"code":"INVALID_ACCESS_TOKEN"}"""
        }) { account ->
            val first = SessionService(store(), account.site, true)
            val second = SessionService(store(), account.site, true)
            assertThrows<SessionUnavailable> { first.current(cookie) }
            assertNotNull(store().snapshot(cookie))
            assertFalse(second.current(cookie))
            assertFalse(first.current(cookie))
            assertEquals(2, calls.get())
        }
    }

    private fun expiredAccess(user: String = "alice"): String {
        val cookie = replica().login(user, "test")
        sql.update("UPDATE web_bff.sessions SET access_until = now() WHERE session_hash = ?", id(cookie))
        return cookie
    }

    @Test
    fun runtimeMayOnlyManageSessionRows() {
        val cookie = replica().login("alice", "test")
        assertTrue(replica().current(cookie))
        assertFalse(replica().current(id(cookie)))
        assertFalse(replica().current(randomId()))
        assertThrows<DataAccessException> { sql.execute("CREATE TABLE web_bff.extra(id int)") }
        assertThrows<DataAccessException> { sql.execute("TRUNCATE web_bff.sessions") }
        assertThrows<DataAccessException> { sql.execute("SELECT * FROM public.flyway_schema_history") }
        val row = sql.queryForMap("SELECT * FROM web_bff.sessions")
        assertEquals(id(cookie), row["session_hash"])
        assertFalse((row["access_cipher"] as ByteArray).decodeToString().contains("alice-access"))
        assertFalse((row["refresh_cipher"] as ByteArray).decodeToString().contains("alice-refresh"))
    }

    @Test
    fun aLostResponseSurvivesProcessRestartWithTheSameKeyAndCredential() {
        val cookie = expiredAccess()
        var attempt: Pair<String, UUID>? = null
        identity.rotate = { token, key ->
            attempt = token to key
            throw SessionUnavailable(30)
        }
        assertEquals(30L, assertThrows<SessionUnavailable> { replica().current(cookie) }.retryAfterSeconds)
        assertThrows<SessionUnavailable> { replica().current(cookie) }
        assertEquals(1, identity.rotations.get())
        val pending = sql.queryForObject("SELECT pending_cipher FROM web_bff.sessions", ByteArray::class.java)!!
        assertFalse(pending.decodeToString().contains(attempt!!.second.toString()))
        sql.update("UPDATE web_bff.sessions SET retry_at = now()")
        identity.rotate = { token, key ->
            assertEquals(attempt, token to key)
            assertEquals("alice-refresh", token)
            Credentials("new-access", "new-refresh", 60, 900)
        }
        assertTrue(replica().current(cookie))
        assertTrue(replica().current(cookie))
        assertEquals(2, identity.rotations.get())
        assertNull(sql.queryForMap("SELECT pending_cipher FROM web_bff.sessions")["pending_cipher"])
        replica().logout(cookie)
        assertEquals("new-refresh", identity.lastLogout)
    }

    @Test
    fun twoReplicasOnlyRotateOnceAndUnrelatedSessionIsIndependent() {
        val a = expiredAccess()
        val b = replica().login("bob", "test")
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        identity.rotate = { _, _ ->
            entered.countDown()
            check(finish.await(10, TimeUnit.SECONDS))
            Credentials("access", "successor", 60, 900)
        }
        Executors.newFixedThreadPool(2).use { pool ->
            val first = pool.submit<Boolean> { replica().current(a) }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                val second = pool.submit<Boolean> {
                    try {
                        replica().current(a)
                    } catch (_: SessionUnavailable) {
                        false
                    }
                }
                assertTrue(replica().current(b))
                assertFalse(second.get(5, TimeUnit.SECONDS))
                assertEquals(1, identity.rotations.get())
            } finally {
                finish.countDown()
            }
            assertTrue(first.get(5, TimeUnit.SECONDS))
        }
        assertTrue(replica().current(a))
        assertEquals(1, identity.rotations.get())
    }

    @Test
    fun lateRefreshCannotReopenSessionAfterConcurrentLogout() {
        val a = expiredAccess()
        val b = replica().login("bob", "test")
        identity.rotate = { _, _ ->
            replica().logout(a)
            Credentials("late", "late-refresh", 60, 900)
        }
        assertFalse(replica().current(a))
        assertEquals("alice-refresh", identity.lastLogout)
        assertFalse(replica().current(a))
        assertTrue(replica().current(b))
    }

    @Test
    fun abandonedLeaseCanBeRecoveredAndOnlyCurrentFenceCanCommit() {
        val cookie = expiredAccess()
        val abandoned = store().access(cookie) as SessionStore.Claim
        sql.update("UPDATE web_bff.sessions SET lease_until = now()")
        val replacement = store().access(cookie) as SessionStore.Claim
        assertEquals(store().key(abandoned), store().key(replacement))
        assertEquals(store().token(abandoned), store().token(replacement))
        assertNotEquals(abandoned.fence, replacement.fence)
        store().discard(abandoned)
        assertTrue(store().complete(replacement, Credentials("new", "successor", 50, 1800)))
        assertFalse(store().complete(abandoned, Credentials("late", "old", 50, 1800)))
        replica().logout(cookie)
        assertEquals("successor", identity.lastLogout)
    }

    @Test
    fun failedLogoutRemainsClosedAndIndependentWorkersDrainOnlyDueRows() {
        val first = replica().login("alice", "test")
        val second = replica().login("bob", "test")
        identity.unavailable = true
        replica().logout(first)
        replica().logout(second)
        assertFalse(replica().current(first))
        assertFalse(replica().current(second))
        replica().maintain()
        assertEquals(2, identity.logoutCalls)
        sql.update("UPDATE web_bff.sessions SET retry_at = now() WHERE session_hash = ?", id(second))
        identity.unavailable = false
        replica().maintain()
        assertEquals("bob-refresh", identity.lastLogout)
        assertEquals(id(first), sql.queryForObject("SELECT session_hash FROM web_bff.sessions", String::class.java))
        sql.update("UPDATE web_bff.sessions SET retry_at = now()")
        replica().maintain()
        assertEquals("alice-refresh", identity.lastLogout)
        assertEquals(0, sql.queryForObject("SELECT count(*) FROM web_bff.sessions", Int::class.java))
    }

    @Test
    fun damagedReceiptDoesNotStarveAnIndependentLogout() {
        val first = replica().login("alice", "test")
        val second = replica().login("bob", "test")
        identity.unavailable = true
        replica().logout(first)
        replica().logout(second)
        sql.update("UPDATE web_bff.sessions SET retry_at = now()")
        sql.update("UPDATE web_bff.sessions SET refresh_cipher = ? WHERE session_hash = ?", byteArrayOf(1), id(first))
        identity.unavailable = false
        replica().maintain()
        assertEquals("bob-refresh", identity.lastLogout)
        assertEquals(id(first), sql.queryForObject("SELECT session_hash FROM web_bff.sessions", String::class.java))
    }

    @Test
    fun unreadableCredentialsFailClosedWithoutPretendingTheBrowserIsAnonymous() {
        val a = replica().login("alice", "test")
        sql.update("UPDATE web_bff.sessions SET access_cipher = ?", byteArrayOf(1))
        assertThrows<SessionUnavailable> { replica().current(a) }
        val b = expiredAccess("bob")
        sql.update("UPDATE web_bff.sessions SET refresh_cipher = ? WHERE session_hash = ?", byteArrayOf(1), id(b))
        assertThrows<SessionUnavailable> { replica().current(b) }
        assertEquals(0, identity.rotations.get())
    }

    @Test
    fun lateSuccessOrRejectionObservesTheReplacementSessionsState() {
        for (rejected in listOf(false, true)) {
            val cookie = expiredAccess()
            identity.rotate = { _, _ ->
                sql.update("UPDATE web_bff.sessions SET lease_until = now() WHERE session_hash = ?", id(cookie))
                val replacement = store().access(cookie) as SessionStore.Claim
                assertTrue(store().complete(replacement, Credentials("current", "successor", 50, 900)))
                if (rejected) throw LoginDenied()
                Credentials("late", "stale", 50, 900)
            }
            assertTrue(replica().current(cookie), "rejected=$rejected")
            replica().logout(cookie)
            assertEquals("successor", identity.lastLogout)
        }
    }

    @Test
    fun expiryWhileWaitingForTheRowLockIsEnforced() {
        val cookie = replica().login("alice", "test")
        verifyExpiryDuringLock { replica().current(cookie) }
    }

    @Test
    fun expiryWhileCommittingARefreshIsEnforced() {
        val cookie = expiredAccess()
        val claim = store().access(cookie) as SessionStore.Claim
        verifyExpiryDuringLock { store().complete(claim, Credentials("new", "successor", 50, 900)) }
    }

    private fun verifyExpiryDuringLock(action: () -> Boolean) {
        connection.connection.use { holder ->
            holder.autoCommit = false
            holder.createStatement().use { lock ->
                lock.execute("UPDATE web_bff.sessions SET expires_at = clock_timestamp() + interval '1 second'")
                holder.commit()
                lock.execute("SELECT session_hash FROM web_bff.sessions FOR UPDATE")
                Executors.newSingleThreadExecutor().use { pool ->
                    val reader = pool.submit<Boolean> { action() }
                    try {
                        lock.execute("SELECT pg_sleep(1.1)")
                    } finally {
                        holder.rollback()
                    }
                    assertFalse(reader.get(5, TimeUnit.SECONDS))
                }
            }
        }
    }

    @Test
    fun expiryAndTerminalFailureStopUseWithoutHarmingOtherAccounts() {
        val a = expiredAccess()
        val b = expiredAccess("bob")
        val c = replica().login("carol", "test")
        sql.update("UPDATE web_bff.sessions SET expires_at = now() WHERE session_hash = ?", id(a))
        assertFalse(replica().current(a))
        identity.rotate = { _, _ -> throw LoginDenied() }
        assertFalse(replica().current(b))
        assertFalse(replica().current(b))
        assertEquals(1, identity.rotations.get())
        replica().maintain()
        assertTrue(replica().current(c))
        assertEquals(id(c), sql.queryForObject("SELECT session_hash FROM web_bff.sessions", String::class.java))
    }

    @Test
    fun probesRejectOwnerAtStartupAndTrackRuntimeDatabaseAccess() {
        val owner = JdbcTemplate(DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password))
        assertThrows<IllegalStateException> { SystemController(owner, binding) }
        val probes = SystemController(sql, binding)
        assertEquals(200, probes.getReadiness().statusCode.value())
        try {
            owner.execute("REVOKE DELETE ON web_bff.sessions FROM web_bff_app")
            assertThrows<IllegalStateException> { SystemController(sql, binding) }
            assertEquals(503, probes.getReadiness().statusCode.value())
            owner.execute("ALTER ROLE web_bff_app NOLOGIN")
            assertEquals(ProbeStatus.Status.not_ready, probes.getReadiness().body?.status)
            assertEquals(ProbeStatus.Status.ok, probes.getLiveness().body?.status)
        } finally {
            owner.execute("ALTER ROLE web_bff_app LOGIN")
            owner.execute("GRANT DELETE ON web_bff.sessions TO web_bff_app")
        }
        assertEquals(ProbeStatus.Status.ok, probes.getReadiness().body?.status)
    }

    @Test
    fun failingBatchCannotStarveTheNextLogoutForever() {
        val service = replica()
        // Same initial outage for all 33 sessions. Only the last provider call can now succeed.
        repeat(32) { service.login("waiting$it", "test") }
        val last = service.login("healthy", "test")
        sql.update(
            """UPDATE web_bff.sessions SET revoked_at = now() - interval '20 seconds',
               access_cipher = NULL, retry_at = now() - interval '10 seconds'""",
        )
        sql.update(
            """UPDATE web_bff.sessions SET revoked_at = now() - interval '5 seconds',
               retry_at = now() - interval '1 second' WHERE session_hash = ?""", id(last),
        )
        var retries = 0
        val provider = object : IdentitySessions by identity {
            override fun logout(token: String) {
                if (token != "healthy-refresh") {
                    retries++
                    throw SessionUnavailable(20)
                }
                identity.logout(token)
            }
        }
        fun runBatch() = SessionService(store(), provider, true).maintain()
        runBatch()
        assertEquals(32, retries)
        assertEquals(0, identity.logoutCalls)
        assertFalse(service.current(last))
        // Move time forward one scheduler period, including the due time of the untouched entry.
        sql.update(
            """UPDATE web_bff.sessions SET revoked_at = revoked_at - interval '30 seconds',
               retry_at = retry_at - interval '30 seconds'""",
        )
        runBatch()
        assertEquals("healthy-refresh", identity.lastLogout)
        assertEquals(1, identity.logoutCalls)
        assertEquals(32, sql.queryForObject("SELECT count(*) FROM web_bff.sessions", Int::class.java))
    }

    @Test
    fun replicaWithWrongKeyCannotWritePendingRotationOrDelayRecovery() {
        val cookie = expiredAccess()
        val wrong = SessionSecrets(ByteArray(32) { 1 }, "site", "https://site.localhost")
        val other = SessionStore(sql, JdbcTransactionManager(connection), wrong)
        assertThrows<SessionUnavailable> { SessionService(other, identity, true).current(cookie) }
        assertEquals(0, identity.rotations.get())
        val row = sql.queryForMap("SELECT pending_cipher, claim_id, lease_until, retry_at FROM web_bff.sessions")
        assertTrue(row.values.all { it == null })
        identity.rotate = { _, _ -> Credentials("recovered", "new", 60, 900) }
        assertTrue(replica().current(cookie))
        assertEquals(1, identity.rotations.get())
    }

    @Test
    fun refreshCapsLongAccessAtRemainingFamilyLifetime() {
        val cookie = expiredAccess()
        identity.rotate = { _, _ -> Credentials("short-access", "new", 900, 60) }
        assertTrue(replica().current(cookie))
        assertEquals(true, sql.queryForObject(
            """SELECT access_until = expires_at AND expires_at <= now() + interval '60 seconds'
               FROM web_bff.sessions""", Boolean::class.java,
        ))
    }

    @Test
    fun zeroFamilyLifetimeIsTerminalOnLoginAndRefresh() {
        val cookie = expiredAccess()
        identity.rotate = { _, _ -> Credentials("expired", "expired", 900, 0) }
        assertFalse(replica().current(cookie))
        assertFalse(replica().current(cookie))
        assertEquals(1, identity.rotations.get())
        val exhausted = object : IdentitySessions by identity {
            override fun login(email: String, password: String) = Credentials("expired", "expired", 900, 0)
        }
        assertThrows<LoginDenied> { SessionService(store(), exhausted, true).login("alice", "test") }
        assertEquals(0, sql.queryForObject("SELECT count(*) FROM web_bff.sessions", Int::class.java))
    }

    @Test
    fun loginAndRefreshDoNotAddResponseDelayToProviderLifetimes() {
        var issuedAt: java.sql.Timestamp? = null
        fun response(): Credentials {
            issuedAt = sql.queryForObject("SELECT clock_timestamp()", java.sql.Timestamp::class.java)
            return Credentials("access", "refresh", 60, 900)
        }
        fun verifyDeadlines() {
            assertEquals(true, sql.queryForObject(
                """SELECT access_until <= ?::timestamptz + interval '60 seconds'
                     AND expires_at <= ?::timestamptz + interval '900 seconds' FROM web_bff.sessions""",
                Boolean::class.java, issuedAt, issuedAt,
            ))
        }
        val provider = object : IdentitySessions by identity {
            override fun login(email: String, password: String) = response()
            override fun refresh(token: String, key: UUID) = response()
        }
        val service = SessionService(store(), provider, true)
        val cookie = service.login("alice", "test")
        verifyDeadlines()
        sql.update("UPDATE web_bff.sessions SET access_until = now()")
        assertTrue(service.current(cookie))
        verifyDeadlines()
    }

    @Test
    fun responseAlreadyExpiredDuringTransportDoesNotGrantAccess() {
        val cookie = expiredAccess()
        identity.rotate = { _, _ ->
            sql.execute("SELECT pg_sleep(1.1)")
            Credentials("expired", "expired", 1, 1)
        }
        assertFalse(replica().current(cookie))
        assertFalse(replica().current(cookie))
        assertEquals(1, identity.rotations.get())
    }

    @Test
    fun longerProviderLifetimeCannotExtendTheOriginalFamily() {
        val cookie = expiredAccess()
        val original = sql.queryForObject(
            "UPDATE web_bff.sessions SET expires_at = now() + interval '30 seconds' RETURNING expires_at",
            java.sql.Timestamp::class.java,
        )
        identity.rotate = { _, _ -> Credentials("access", "refresh", 900, 3600) }
        assertTrue(replica().current(cookie))
        val row = sql.queryForMap("SELECT access_until, expires_at FROM web_bff.sessions")
        assertEquals(original, row["expires_at"])
        assertEquals(original, row["access_until"])
    }

    @Test
    fun closingFamilyWhileWaitingToCommitCannotUseAnOlderDatabaseDeadline() {
        val cookie = expiredAccess()
        val claim = store().access(cookie) as SessionStore.Claim
        // The existing row is still valid for minutes. The provider reports a shorter remaining life.
        connection.connection.use { holder ->
            holder.autoCommit = false
            holder.createStatement().use { lock ->
                lock.execute("SELECT session_hash FROM web_bff.sessions FOR UPDATE")
                Executors.newSingleThreadExecutor().use { pool ->
                    val worker = pool.submit<Boolean> { store().complete(claim, Credentials("last", "last", 1, 1)) }
                    try {
                        lock.execute("SELECT pg_sleep(1.1)")
                    } finally {
                        holder.rollback()
                    }
                    assertFalse(worker.get(5, TimeUnit.SECONDS))
                }
            }
        }
        assertFalse(replica().current(cookie))
        assertEquals(0, identity.rotations.get())
    }

    private class StubIdentity : IdentitySessions {
        var unavailable = false
        var logoutCalls = 0
        var lastLogout = ""
        val rotations = AtomicInteger()
        var rotate: (String, UUID) -> Credentials = { _, _ -> error("Unexpected rotation") }
        override fun login(email: String, password: String) = Credentials("$email-access", "$email-refresh", 60, 900)
        override fun refresh(token: String, key: UUID): Credentials {
            rotations.incrementAndGet()
            return rotate(token, key)
        }

        override fun logout(token: String) {
            logoutCalls++
            if (unavailable) throw SessionUnavailable(60)
            lastLogout = token
        }
    }
}
