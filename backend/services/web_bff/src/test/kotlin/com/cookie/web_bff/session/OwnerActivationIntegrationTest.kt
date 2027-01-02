package com.cookie.web_bff.session

import com.cookie.web_bff.generated.browser.model.BrowserActivationSetup
import com.cookie.web_bff.generated.browser.model.BrowserActivationStart
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.support.JdbcTransactionManager
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.time.OffsetDateTime
import java.util.UUID

@Tag("integration")
@Testcontainers
class OwnerActivationIntegrationTest {
    companion object {
        @Container @JvmStatic
        val postgres = PostgreSQLContainer("postgres:18.6").withUsername("owner").withDatabaseName("web_bff_admin")
        private val master = ByteArray(32) { it.toByte() }
        private const val ORIGIN = "https://admin.localhost"
        private lateinit var connection: DriverManagerDataSource

        @BeforeAll @JvmStatic
        fun migrate() {
            val admin = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
            val password = randomId()
            JdbcTemplate(admin).execute("CREATE ROLE web_bff_app LOGIN PASSWORD '$password'")
            StoreBinding("admin", ORIGIN, master).migrate(admin)
            connection = DriverManagerDataSource(postgres.jdbcUrl, "web_bff_app", password)
        }
    }

    private val identity = OwnerFixture()
    private val input = BrowserActivationStart(randomId(), randomId())
    private fun replica(): SessionService {
        val store = SessionStore(
            JdbcTemplate(connection), JdbcTransactionManager(connection), SessionSecrets(master, "admin", ORIGIN),
        )
        return SessionService(store, identity, true)
    }

    @Test
    fun `a setup started on an old nonce survives the original deadline and excludes competing logins`() {
        val service = replica()
        val store = service.store
        val nonce = service.anonymousNonce(null)
        val hash = store.secrets.hash(nonce)
        store.db.update(
            "UPDATE web_bff.login_intents SET expires_at=clock_timestamp()+interval '1 minute' WHERE nonce_hash=?", hash,
        )
        identity.duringStart = {
            // A second replica sees the committed reservation before Identity returns its URI.
            assertThrows<LoginConflict> { replica().login("owner", input.password, nonce, "123456") }
            assertThrows<LoginConflict> { replica().activation!!.start(nonce, input) }
        }
        service.activation!!.start(nonce, input)
        // Simulate the passage of two minutes on the browser intent without a wall-clock sleep.
        store.db.update("UPDATE web_bff.login_intents SET expires_at=expires_at-interval '2 minutes' WHERE nonce_hash=?", hash)
        assertEquals(nonce, replica().anonymousNonce(nonce))
        assertThrows<LoginDenied> { replica().activation!!.confirm(nonce, "654321") }
        assertThrows<LoginConflict> { replica().login("owner", input.password, nonce, "123456") }
        assertEquals(0, identity.loginCalls)
        replica().activation!!.confirm(nonce, "123456")
        val cookie = replica().login("owner", input.password, nonce, "123457")
        assertTrue(replica().current(cookie))
    }

    @Test
    fun crashAfterConfirmationStillPermitsFreshLoginEvenAfterRejectedRetry() {
        val nonce = replica().anonymousNonce(null)
        replica().activation!!.start(nonce, input)
        identity.afterConfirmation = { throw SimulatedCrash() }
        assertThrows<SimulatedCrash> { replica().activation!!.confirm(nonce, "123456") }
        assertThrows<LoginDenied> { replica().activation!!.confirm(nonce, "123456") }
        assertEquals(0, identity.loginCalls)
        assertThrows<LoginDenied> { replica().login("owner", input.password, nonce, "123456") }
        assertTrue(replica().current(replica().login("owner", input.password, nonce, "123457")))
    }

    private class SimulatedCrash : Error()

    @Test
    fun `a lost confirmation reply permits a fresh login without granting a session itself`() {
        val nonce = replica().anonymousNonce(null)
        replica().activation!!.start(nonce, input)
        identity.loseAfterConfirmation = true
        assertThrows<SessionUnavailable> { replica().activation!!.confirm(nonce, "123456") }
        assertEquals(nonce, replica().anonymousNonce(nonce))
        assertThrows<LoginDenied> { replica().login("owner", input.password, nonce, "123456") }
        val cookie = replica().login("owner", input.password, nonce, "123457")
        assertTrue(replica().current(cookie))
        assertThrows<LoginConflict> { replica().activation!!.confirm(nonce, "123456") }
    }

    @Test
    fun `an uncommitted confirmation remains retryable after an uncertain response and a rejected login`() {
        val nonce = replica().anonymousNonce(null)
        replica().activation!!.start(nonce, input)
        identity.unreachable = true
        assertThrows<SessionUnavailable> { replica().activation!!.confirm(nonce, "123456") }
        identity.unreachable = false
        assertThrows<LoginDenied> { replica().login("owner", input.password, nonce, "123457") }
        replica().activation!!.confirm(nonce, "123456")
        assertTrue(replica().current(replica().login("owner", input.password, nonce, "123457")))
    }

    @Test
    fun `logout cancels the setup and a fresh anonymous browser cannot resume it`() {
        val nonce = replica().anonymousNonce(null)
        replica().activation!!.start(nonce, input)
        replica().logout(null, nonce)
        assertThrows<LoginConflict> { replica().activation!!.confirm(nonce, "123456") }
        assertThrows<LoginConflict> { replica().activation!!.confirm(replica().anonymousNonce(nonce), "123456") }
    }

    private class OwnerFixture : OwnerSessions {
        val owner: UUID = UUID.randomUUID()
        val setup: UUID = UUID.randomUUID()
        var duringStart: () -> Unit = {}
        var afterConfirmation: () -> Unit = {}
        var loginCalls = 0
        var unreachable = false
        var loseAfterConfirmation = false
        private var activated = false

        override fun start(input: BrowserActivationStart): OwnerSessions.Start {
            duringStart()
            return OwnerSessions.Start(setup, BrowserActivationSetup("otpauth://totp/test", OffsetDateTime.now().plusMinutes(10)))
        }

        override fun confirm(id: UUID, code: String) {
            if (unreachable) throw SessionUnavailable()
            if (activated || id != setup || code != "123456") throw LoginDenied()
            activated = true
            afterConfirmation()
            if (loseAfterConfirmation) throw SessionUnavailable()
        }

        override fun signIn(name: String, password: String, factor: String?): Credentials {
            loginCalls++
            if (!activated || factor != "123457") throw LoginDenied()
            val token = randomId()
            return Credentials(token, token, 300, 300, owner, UUID.randomUUID())
        }

        override fun active(session: AuthorizedSession) = session.account == owner && activated
        override fun refresh(token: String, key: UUID): Credentials = error("Owner sessions cannot refresh")
        override fun logout(token: String) = Unit
    }
}
