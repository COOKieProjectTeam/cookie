package com.cookie.web_bff.session

import com.cookie.web_bff.generated.runtime.model.ProbeStatus
import com.cookie.web_bff.runtime.SystemController
import org.flywaydb.core.Flyway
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
        val postgres = PostgreSQLContainer("postgres:18.6").withUsername("owner").withDatabaseName("web_bff")

        private val password = randomId()
        private lateinit var connection: DriverManagerDataSource
        private lateinit var sql: JdbcTemplate

        @BeforeAll
        @JvmStatic
        fun migrate() {
            val admin = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
            JdbcTemplate(admin).execute("CREATE ROLE web_bff_app LOGIN PASSWORD '$password'")
            val flyway = Flyway.configure().dataSource(admin).load()
            assertTrue(flyway.migrate().migrationsExecuted > 0)
            assertEquals(0, flyway.migrate().migrationsExecuted)
            connection = DriverManagerDataSource(postgres.jdbcUrl, "web_bff_app", password)
            sql = JdbcTemplate(connection)
        }
    }

    private val secrets = SessionSecrets(ByteArray(32) { it.toByte() }, "site", "https://site.localhost")
    private val identity = StubIdentity()
    private fun store() = SessionStore(sql, JdbcTransactionManager(connection), secrets)
    private fun replica() = SessionService(store(), identity, true)
    private fun id(cookie: String) = requireNotNull(secrets.hash(cookie))

    @BeforeEach
    fun clean() {
        sql.update("DELETE FROM web_bff.sessions")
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
        assertThrows<IllegalStateException> { SystemController(owner) }
        val probes = SystemController(sql)
        assertEquals(200, probes.getReadiness().statusCode.value())
        try {
            owner.execute("REVOKE DELETE ON web_bff.sessions FROM web_bff_app")
            assertThrows<IllegalStateException> { SystemController(sql) }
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
