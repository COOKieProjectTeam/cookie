package com.cookie.media

import org.flywaydb.core.Flyway
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.containers.GenericContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import java.util.UUID

/** Dedicated disposable cluster; never point the local override at a shared DB. */
internal data class MediaTestStack(val owner: JdbcTemplate, val url: String, val natsUrl: String) {
    companion object {
        private class Broker : GenericContainer<Broker>("nats:2.14.6-alpine")
        private val broker by lazy { Broker().withCommand("-js").withExposedPorts(4222).also { it.start() } }
        private val db by lazy {
            PostgreSQLContainer("postgres:18.6").withUsername("owner").withPassword("test").also { it.start() }
        }

        @Synchronized fun start(target: String? = null): MediaTestStack {
            val port = System.getenv("MEDIA_TEST_PG_PORT")?.toInt()
            val nats = System.getenv("MEDIA_TEST_NATS_PORT")?.toInt()?.let { "nats://127.0.0.1:$it" }
                ?: "nats://${broker.host}:${broker.getMappedPort(4222)}"
            val base = if (port == null) db.jdbcUrl.substringBeforeLast('/') else "jdbc:postgresql://127.0.0.1:$port"
            val management = JdbcTemplate(DriverManagerDataSource("$base/postgres", "owner", "test"))
            val name = "media_" + UUID.randomUUID().toString().replace("-", "")
            management.execute("CREATE DATABASE $name")
            if (management.queryForObject("SELECT count(*) FROM pg_roles WHERE rolname='media_app'", Int::class.java) == 0) {
                management.execute("CREATE ROLE media_app LOGIN PASSWORD 'media-test-app'")
            }
            val source = DriverManagerDataSource("$base/$name", "owner", "test")
            Flyway.configure().dataSource(source).apply { if (target != null) target(target) }.load().migrate()
            return MediaTestStack(JdbcTemplate(source), "$base/$name", nats)
        }
    }
}
