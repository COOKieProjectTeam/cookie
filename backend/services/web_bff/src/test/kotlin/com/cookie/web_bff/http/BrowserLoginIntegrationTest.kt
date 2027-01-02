package com.cookie.web_bff.http

import com.cookie.web_bff.session.*
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@Tag("integration")
@Testcontainers
class BrowserLoginIntegrationTest {
    companion object {
        const val HOST = "site.localhost"
        const val ORIGIN = "https://$HOST"
        val master = ByteArray(32) { it.toByte() }

        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:18.6").withUsername("owner").withDatabaseName("web_bff_site")
        lateinit var ds: DriverManagerDataSource

        @BeforeAll
        @JvmStatic
        fun migrate() {
            val owner = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
            val password = randomId()
            JdbcTemplate(owner).execute("CREATE ROLE web_bff_app LOGIN PASSWORD '$password'")
            StoreBinding("site", ORIGIN, master).migrate(owner)
            ds = DriverManagerDataSource(postgres.jdbcUrl, "web_bff_app", password)
        }
    }

    private val sql = JdbcTemplate(ds)
    private val secrets = SessionSecrets(master, "site", ORIGIN)
    private val settings = BrowserSettings(false, ORIGIN, "__Host-web", secrets.csrfKey)
    private val json = JsonMapper.builder().findAndAddModules().also(BrowserJson()::customize).build()
    private val calls = AtomicInteger()
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)
    @BeforeEach
    fun resetDatabase() {
        sql.update("DELETE FROM web_bff.login_intents")
        sql.update("DELETE FROM web_bff.sessions")
    }

    private val provider = object : IdentitySessions {
        override fun login(email: String, password: String): Credentials {
            if (calls.incrementAndGet() == 1) {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
            return Credentials("$email-access", "$email-refresh", 60, 900)
        }
        override fun refresh(token: String, key: UUID): Credentials = error("Unexpected rotation")
        override fun logout(token: String) = Unit
    }

    private fun replica() = SessionService(SessionStore(sql, JdbcTransactionManager(ds), secrets), provider, true)
    private fun browser() = MockMvcBuilders.standaloneSetup(BrowserController(
        object : MockHttpServletRequest() {
            override fun getCookies(): Array<out Cookie>? =
                (RequestContextHolder.currentRequestAttributes() as ServletRequestAttributes).request.cookies
        }, settings, replica(),
    )).setMessageConverters(JacksonJsonHttpMessageConverter(json))
        .addFilters<StandaloneMockMvcBuilder>(BrowserSecurity(settings)).build()

    private fun status(vararg cookies: Cookie) = browser().perform(
        get("/api/session").header("Host", HOST).apply { if (cookies.isNotEmpty()) cookie(*cookies) },
    ).andReturn().response

    private fun change(snapshot: MockHttpServletResponse, email: String? = null): MockHttpServletResponse {
        val path = if (email == null) "/api/logout" else "/api/login"
        val proof = json.readTree(snapshot.contentAsByteArray).path("csrfToken").asString()
        val request = post(path).cookie(*snapshot.cookies).header("Host", HOST)
            .header("Origin", ORIGIN).header("X-CSRF-Token", proof)
        if (email != null) request.contentType("application/json")
            .content(json.writeValueAsBytes(mapOf("email" to email, "password" to "test")))
        return browser().perform(request).andReturn().response
    }

    @Test
    fun twoTabsCannotOpenTwoSessionsWithOneAnonymousSnapshot() {
        val first = status()
        Executors.newSingleThreadExecutor().use { pool ->
            val winner = pool.submit<MockHttpServletResponse> { change(first, "one@example.invalid") }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                val duplicate = change(first, "two@example.invalid")
                assertEquals(409, duplicate.status)
                assertTrue(duplicate.cookies.isEmpty())
            } finally {
                release.countDown()
            }
            val accepted = winner.get(5, TimeUnit.SECONDS)
            assertEquals(200, accepted.status)
            assertEquals(204, change(accepted).status)
            assertEquals(409, change(first, "two@example.invalid").status)
            assertEquals(1, calls.get())
            assertFalse(json.readTree(status(*accepted.cookies).contentAsByteArray).path("authenticated").asBoolean())
        }
    }

    @Test
    fun logoutDuringLoginPreventsLateSuccess() {
        val first = status()
        Executors.newSingleThreadExecutor().use { pool ->
            val pending = pool.submit<MockHttpServletResponse> { change(first, "one@example.invalid") }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertEquals(204, change(first).status)
            } finally {
                release.countDown()
            }
            val late = pending.get(5, TimeUnit.SECONDS)
            assertEquals(409, late.status)
            assertTrue(late.cookies.isEmpty())
        }
    }

    @Test
    fun readAfterLostResponseCancelsOnlyTheUnconfirmedLogin() {
        release.countDown()
        val anonymous = status()
        val delayed = change(anonymous, "one@example.invalid")
        val restored = status(*anonymous.cookies)
        assertEquals(204, change(restored).status)
        assertFalse(json.readTree(status(*delayed.cookies).contentAsByteArray).path("authenticated").asBoolean())
    }

    @Test
    fun acknowledgedSessionCannotBeCancelledWithOldAnonymousState() {
        release.countDown()
        val anonymous = status()
        val signed = change(anonymous, "one@example.invalid")
        assertTrue(json.readTree(status(*signed.cookies).contentAsByteArray).path("authenticated").asBoolean())
        assertEquals(204, change(anonymous).status)
        assertTrue(json.readTree(status(*signed.cookies).contentAsByteArray).path("authenticated").asBoolean())
    }

    @Test
    fun reconciliationFencesAnOutstandingProviderCall() {
        val first = status()
        Executors.newSingleThreadExecutor().use { pool ->
            val pending = pool.submit<MockHttpServletResponse> { change(first, "one@example.invalid") }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                val replacement = status(*first.cookies)
                assertEquals(204, change(replacement).status)
            } finally {
                release.countDown()
            }
            assertEquals(409, pending.get(5, TimeUnit.SECONDS).status)
        }
    }

    @Test
    fun reconciliationWaitingForPublicationSeesTheCommittedSession() {
        val store = SessionStore(sql, JdbcTransactionManager(ds), secrets)
        val nonce = store.intents.prepare(null)
        val attempt = store.intents.claim(nonce)
        Executors.newSingleThreadExecutor().use { pool ->
            val (cookie, recovery) = checkNotNull(TransactionTemplate(JdbcTransactionManager(ds)).execute {
                // Pause publication between attaching the new row and commit.
                val cookie = store.create(Credentials("access", "refresh", 60, 900), attempt.startedAt)
                sql.update("UPDATE web_bff.login_intents SET session_hash = ? WHERE nonce_hash = ?",
                    secrets.hash(cookie), attempt.hash)
                val recovery = pool.submit<String> { store.intents.prepare(nonce) }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                val pid = sql.queryForObject("SELECT pg_backend_pid()", Int::class.java)!!
                while (sql.queryForObject(
                        "SELECT EXISTS(SELECT FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid)))",
                        Boolean::class.java, pid,
                    ) != true
                ) {
                    check(System.nanoTime() < deadline) { "Recovery did not reach the row lock" }
                    sql.execute("SELECT pg_stat_clear_snapshot()")
                    Thread.sleep(10)
                }
                cookie to recovery
            })
            assertNotEquals(nonce, recovery.get(5, TimeUnit.SECONDS))
            assertFalse(replica().current(cookie))
        }
    }

    @Test
    fun neverAcknowledgedLoginExpiresAndItsRefreshIsRevoked() {
        release.countDown()
        val abandoned = change(status(), "one@example.invalid")
        val hash = secrets.hash(abandoned.getCookie(settings.cookieName)!!.value)
        assertEquals(1, sql.update("UPDATE web_bff.login_intents SET expires_at = now() WHERE session_hash = ?", hash))
        assertFalse(json.readTree(status(*abandoned.cookies).contentAsByteArray).path("authenticated").asBoolean())
        assertEquals(true, sql.queryForObject(
            "SELECT revoked_at IS NOT NULL AND access_cipher IS NULL FROM web_bff.sessions WHERE session_hash = ?",
            Boolean::class.java, hash,
        ))
        replica().maintain()
        assertEquals(0, sql.queryForObject("SELECT count(*) FROM web_bff.sessions WHERE session_hash = ?", Int::class.java, hash))
    }

    @Test
    fun abandonedLoginWithNoLaterRequestIsRevokedByTheWorker() {
        release.countDown()
        val abandoned = change(status(), "one@example.invalid")
        val hash = secrets.hash(abandoned.getCookie(settings.cookieName)!!.value)
        assertEquals(1, sql.update("UPDATE web_bff.login_intents SET expires_at = now() WHERE session_hash = ?", hash))
        replica().maintain()
        assertEquals(0, sql.queryForObject("SELECT count(*) FROM web_bff.sessions", Int::class.java))
        assertEquals(0, sql.queryForObject("SELECT count(*) FROM web_bff.login_intents", Int::class.java))
    }

    @Test
    fun slowLoginStillRevokesALiveRefreshAfterAccessExpiry() {
        val delivered = AtomicInteger()
        val slow = object : IdentitySessions by provider {
            override fun login(email: String, password: String): Credentials {
                sql.execute("SELECT pg_sleep(1.1)")
                return Credentials("late", "still-live", 1, 900)
            }

            override fun logout(token: String) {
                assertEquals("still-live", token)
                delivered.incrementAndGet()
            }
        }
        val service = SessionService(SessionStore(sql, JdbcTransactionManager(ds), secrets), slow, true)
        assertThrows(LoginConflict::class.java) {
            service.login("one@example.invalid", "test", service.anonymousNonce(null))
        }
        service.maintain()
        assertEquals(1, delivered.get())
    }

    @Test
    fun disabledSignInNeverDisablesLocalLogout() {
        val active = replica()
        release.countDown()
        val cookie = active.login("one@example.invalid", "test", active.anonymousNonce(null))
        val disabled = SessionService(SessionStore(sql, JdbcTransactionManager(ds), secrets), provider, false)
        disabled.logout(cookie)
        assertFalse(active.current(cookie))
    }

    @Test
    fun logoutOfUnacknowledgedLoginRevokesItsResultBeforeDelivery() {
        release.countDown()
        val first = status()
        val delayed = change(first, "one@example.invalid")
        assertEquals(200, delayed.status)
        assertEquals(204, change(first).status)
        assertFalse(json.readTree(status(*delayed.cookies).contentAsByteArray).path("authenticated").asBoolean())
    }
}
