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
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.mock.env.MockEnvironment
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.util.Base64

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
        assertTrue(binding.migrate(owner).migrationsExecuted > 0)
        val probes = SystemController(sql, binding)
        assertEquals(200, probes.getReadiness().statusCode.value())
        assertThrows<DataAccessException> { sql.execute("DELETE FROM web_bff.store_binding") }
        assertThrows<DataAccessException> { sql.execute("UPDATE web_bff.store_binding SET realm = 'admin'") }
        assertThrows<DataAccessException> { sql.execute("TRUNCATE web_bff.store_binding") }
        val wrongKey = Base64.getEncoder().encodeToString(ByteArray(32) { 5 })
        for (invalid in listOf(config("admin"), config("site", wrongKey), config("site", origin = "https://other.invalid"))) {
            assertThrows<IllegalStateException> { invalid.storeBinding().migrate(owner) }
            assertThrows<IllegalStateException> { SystemController(sql, invalid.storeBinding()) }
            assertThrows<IllegalStateException> { invalid.sessionService(runtime, tools.jackson.databind.json.JsonMapper.builder().build(),
                org.springframework.beans.factory.support.DefaultListableBeanFactory().getBeanProvider(OwnerSessions::class.java)).maintain() }
            assertEquals(2, sql.queryForObject("SELECT count(*) FROM web_bff.sessions", Int::class.java))
        }
        assertEquals(0, binding.migrate(owner).migrationsExecuted)
        val service = site.sessionService(runtime, tools.jackson.databind.json.JsonMapper.builder().build(),
                org.springframework.beans.factory.support.DefaultListableBeanFactory().getBeanProvider(OwnerSessions::class.java))
        service.maintain()
        assertTrue(service.current(cookie))
        assertEquals(1, sql.queryForObject("SELECT count(*) FROM web_bff.sessions", Int::class.java))
        JdbcTemplate(owner).execute("GRANT UPDATE ON web_bff.store_binding TO web_bff_app")
        assertEquals(503, probes.getReadiness().statusCode.value())
        assertThrows<IllegalStateException> { site.sessionService(runtime, tools.jackson.databind.json.JsonMapper.builder().build(),
                org.springframework.beans.factory.support.DefaultListableBeanFactory().getBeanProvider(OwnerSessions::class.java)) }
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
        assertThrows<IllegalStateException> { config("site").sessionService(runtime, tools.jackson.databind.json.JsonMapper.builder().build(),
                org.springframework.beans.factory.support.DefaultListableBeanFactory().getBeanProvider(OwnerSessions::class.java)) }
        admin.sessionService(runtime, tools.jackson.databind.json.JsonMapper.builder().build(),
                org.springframework.beans.factory.support.DefaultListableBeanFactory().getBeanProvider(OwnerSessions::class.java))
    }
}
