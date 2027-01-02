package com.cookie.web_bff.session

import com.cookie.web_bff.runtime.SystemController
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.MigrationVersion
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.support.DefaultListableBeanFactory
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.mock.env.MockEnvironment
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.json.JsonMapper
import java.util.Base64
import javax.sql.DataSource

@Tag("integration")
@Testcontainers
class StoreBindingIntegrationTest {
    companion object {
        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:18.6").withUsername("owner").withDatabaseName("web_bff_site")
        private val password = randomId()

        @BeforeAll
        @JvmStatic
        fun prepare() {
            val owner = JdbcTemplate(DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password))
            owner.execute("CREATE ROLE web_bff_app LOGIN PASSWORD '$password'")
            owner.execute("CREATE DATABASE web_bff_admin")
        }
    }

    private val key = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })

    private fun SessionConfiguration.service(runtime: DataSource) = sessionService(
        runtime, JsonMapper.builder().build(), DefaultListableBeanFactory().getBeanProvider(OwnerSessions::class.java),
    )

    private fun config(realm: String, master: String = key, origin: String = "https://$realm.localhost", demo: String = "") =
        SessionConfiguration(
            MockEnvironment()
                .withProperty("web-bff.key", master)
                .withProperty("web-bff.realm", realm)
                .withProperty("web-bff.origin", origin)
                .withProperty("web-bff.demo-password", demo),
        )

    @Test
    fun rejectWrongRealmOrKeyBeforeScheduledMaintenanceCanRun() {
        val owner = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
        Flyway.configure().dataSource(owner).target(MigrationVersion.fromVersion("1")).load().migrate()
        val runtime = DriverManagerDataSource(postgres.jdbcUrl, "web_bff_app", password)
        val sql = JdbcTemplate(runtime)
        sql.update(
            """INSERT INTO web_bff.sessions (session_hash, access_cipher, refresh_cipher, access_until, expires_at)
               VALUES (?, ?, ?, now(), now())""",
            randomId(), byteArrayOf(1), byteArrayOf(2),
        )
        val secrets = SessionSecrets(Base64.getDecoder().decode(key), "site", "https://site.localhost")
        val cookie = randomId()
        val hash = requireNotNull(secrets.hash(cookie))
        sql.update(
            """INSERT INTO web_bff.sessions (session_hash, access_cipher, refresh_cipher, access_until, expires_at)
               VALUES (?, ?, ?, now() + interval '1 minute', now() + interval '2 minutes')""",
            hash, secrets.seal(hash, "access", "old"), secrets.seal(hash, "refresh", "refresh"),
        )
        val site = config("site", demo = randomId())
        val binding = site.storeBinding()
        Flyway.configure().dataSource(owner).target(MigrationVersion.fromVersion("7"))
            .placeholders(mapOf("storeRealm" to "site", "storeVerifier" to binding.bootstrap.substringAfter(':')))
            .load().migrate()
        assertThrows<IllegalStateException> { site.service(runtime) }
        val nonceHash = randomId()
        Flyway.configure().dataSource(owner).target(MigrationVersion.fromVersion("11"))
            .placeholders(mapOf("storeRealm" to "site", "storeVerifier" to binding.bootstrap.substringAfter(':')))
            .load().migrate()
        sql.update(
            """INSERT INTO web_bff.activations(nonce_hash,activation_cipher,expires_at,confirm_uncertain)
               VALUES (?,?,now()+interval '1 minute',true)""", nonceHash, byteArrayOf(1),
        )
        assertThrows<IllegalStateException> { site.service(runtime) }
        assertTrue(binding.migrate(owner).migrationsExecuted > 0)
        assertEquals(1, sql.queryForObject(
            "SELECT unresolved_confirmations FROM web_bff.activations WHERE nonce_hash=?", Int::class.java, nonceHash,
        ))
        val probes = SystemController(sql, binding)
        assertEquals(200, probes.getReadiness().statusCode.value())
        assertThrows<DataAccessException> { sql.execute("DELETE FROM web_bff.store_binding") }
        assertThrows<DataAccessException> { sql.execute("UPDATE web_bff.store_binding SET realm = 'admin'") }
        assertThrows<DataAccessException> { sql.execute("TRUNCATE web_bff.store_binding") }
        val wrongKey = Base64.getEncoder().encodeToString(ByteArray(32) { 5 })
        for (invalid in listOf(config("admin"), config("site", wrongKey), config("site", origin = "https://other.invalid"))) {
            assertThrows<IllegalStateException> { invalid.storeBinding().migrate(owner) }
            assertThrows<IllegalStateException> { SystemController(sql, invalid.storeBinding()) }
            assertThrows<IllegalStateException> { invalid.service(runtime).maintain() }
            assertEquals(2, sql.queryForObject("SELECT count(*) FROM web_bff.sessions", Int::class.java))
        }
        assertEquals(0, binding.migrate(owner).migrationsExecuted)
        val service = site.service(runtime)
        service.maintain()
        assertTrue(service.current(cookie))
        assertEquals(1, sql.queryForObject("SELECT count(*) FROM web_bff.sessions", Int::class.java))
        val ddl = JdbcTemplate(owner)
        ddl.execute("REVOKE INSERT ON web_bff.inbox_events FROM web_bff_app")
        assertEquals(503, probes.getReadiness().statusCode.value())
        ddl.execute("GRANT INSERT ON web_bff.inbox_events TO web_bff_app")
        ddl.execute("ALTER TABLE web_bff.sessions DISABLE TRIGGER guard_session_account")
        assertEquals(503, probes.getReadiness().statusCode.value())
        ddl.execute("ALTER TABLE web_bff.sessions ENABLE TRIGGER guard_session_account")
        assertEquals(200, probes.getReadiness().statusCode.value())
        ddl.execute("GRANT UPDATE ON web_bff.store_binding TO web_bff_app")
        assertEquals(503, probes.getReadiness().statusCode.value())
        assertThrows<IllegalStateException> { site.service(runtime) }
    }

    @Test
    fun freshAdminStoreChecksProvisionedBindingBeforeMigrating() {
        val url = postgres.jdbcUrl.replace("/web_bff_site", "/web_bff_admin")
        val owner = DriverManagerDataSource(url, postgres.username, postgres.password)
        val admin = config("admin")
        val binding = admin.storeBinding()
        val sql = JdbcTemplate(owner)
        sql.execute("ALTER DATABASE web_bff_admin SET web_bff.bootstrap_binding = '${binding.bootstrap}'")
        assertThrows<IllegalStateException> { config("site").storeBinding().migrate(owner) }
        assertThrows<IllegalStateException> {
            config("admin", Base64.getEncoder().encodeToString(ByteArray(32) { 5 })).storeBinding().migrate(owner)
        }
        assertTrue(sql.queryForObject("SELECT to_regclass('web_bff.sessions') IS NULL", Boolean::class.java) == true)
        StoreBinding.provisioned("admin", binding.bootstrap).migrate(owner)
        val runtime = DriverManagerDataSource(url, "web_bff_app", password)
        assertThrows<IllegalStateException> { config("site").service(runtime) }
        admin.service(runtime)
        sql.execute("GRANT SELECT ON web_bff.account_tombstones TO web_bff_app")
        assertThrows<IllegalStateException> { admin.service(runtime) }
        sql.execute("REVOKE SELECT ON web_bff.account_tombstones FROM web_bff_app")
        admin.service(runtime)
        assertThrows<DataAccessException> { JdbcTemplate(runtime).queryForList("SELECT * FROM web_bff.receipt_limits") }
        sql.execute("ALTER TABLE web_bff.activations DROP COLUMN unresolved_confirmations")
        assertThrows<IllegalStateException> { admin.service(runtime) }
    }
}
