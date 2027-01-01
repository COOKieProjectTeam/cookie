package com.cookie.user

import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.core.JdbcTemplate
import org.flywaydb.core.Flyway
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import com.cookie.user.persistence.JdbcUserStore
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.sql.DriverManager

@Tag("integration")
@Testcontainers
class UserMigrationPlanIntegrationTest {
    @Test fun `counter backfill scans retained outbox once for many profiles`() {
        DriverManager.getConnection(postgres.jdbcUrl,postgres.username,postgres.password).use { connection ->
            connection.autoCommit=false
            connection.createStatement().use { sql ->
                sql.execute("""CREATE TEMP TABLE profiles(user_id uuid PRIMARY KEY,profile_version bigint DEFAULT 1,
                    aggregate_version bigint,goal_revision bigint,hydration_revision bigint)""")
                sql.execute("CREATE TEMP TABLE outbox_events(user_id uuid,aggregate_version bigint)")
                sql.execute("CREATE TEMP TABLE nutrition_goal_versions(user_id uuid,revision bigint)")
                sql.execute("CREATE TEMP TABLE hydration_goal_versions(user_id uuid,revision bigint)")
                sql.execute("INSERT INTO profiles(user_id) SELECT md5(n::text)::uuid FROM generate_series(1,64) n")
                sql.execute("INSERT INTO outbox_events SELECT md5((n%64+1)::text)::uuid,n FROM generate_series(1,512) n")
                sql.execute("ANALYZE profiles")
                sql.execute("ANALYZE outbox_events")
                val migration=requireNotNull(javaClass.getResource("/db/migration/V003__independent_versions.sql")).readText()
                val backfill=migration.substringAfter("CHECK(hydration_revision >= 0);")
                    .substringBefore("-- Replace the convergence function:")
                val plan=sql.executeQuery("EXPLAIN (ANALYZE, FORMAT JSON) $backfill").use {
                    check(it.next());JsonMapper.builder().build().readTree(it.getString(1))[0].path("Plan")
                }
                fun outboxScans(node:JsonNode):List<JsonNode> =
                    (if(node.path("Relation Name").takeIf { it.isString }?.stringValue()=="outbox_events") listOf(node) else emptyList()) +
                        node.path("Plans").takeIf { it.isArray }?.flatMap(::outboxScans).orEmpty()
                assertThat(outboxScans(plan)).isNotEmpty().allSatisfy {
                    assertThat(it.path("Actual Loops").intValue()).describedAs("retained outbox scan loops").isEqualTo(1)
                }
            }
            connection.rollback()
        }
    }

    @Test fun `v5 upgrade preserves receipts and journal and removes old default grants`() {
        val source = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
        val owner = JdbcTemplate(source)
        owner.execute("CREATE ROLE user_app LOGIN PASSWORD 'runtime-test-only'")
        Flyway.configure().dataSource(source).target("5").load().migrate()
        owner.execute("ALTER DEFAULT PRIVILEGES GRANT SELECT ON TABLES TO user_app")
        owner.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT ALL ON SEQUENCES TO user_app")
        val runtime = DriverManagerDataSource(postgres.jdbcUrl, "user_app", "runtime-test-only")
        val db = JdbcTemplate(runtime)
        val tx = TransactionTemplate(
            DataSourceTransactionManager(runtime),
        )
        val store = JdbcUserStore(db, tx, JsonMapper.builder().findAndAddModules().build(),
            Clock.fixed(Instant.parse("2026-03-08T06:59:59Z"), ZoneOffset.UTC))
        val account = store.newId()
        val key = UUID.randomUUID()
        val original = store.command(account, key, "hydration", 2200, com.cookie.user.domain.HydrationGoal::class.java) {
            val water = com.cookie.user.domain.HydrationGoal(store.newId(), java.time.LocalDate.parse("2026-03-08"), 1L, 2200)
            store.event(account, "user.hydration_goal.changed", store.bump(account), mapOf(
                "userId" to account, "id" to water.id, "revision" to 1, "targetMl" to 2200, "effectiveFrom" to water.effectiveFrom))
            water
        }
        val facts = db.queryForList("SELECT envelope::text FROM progress_source_facts ORDER BY source_seq", String::class.java)
        assertThat(facts).hasSize(2)
        Flyway.configure().dataSource(source).load().migrate()
        owner.execute("SELECT user_apply_runtime_grants()")
        assertThat(store.setHydration(account, key, 2200)).isEqualTo(original)
        assertThat(db.queryForList("SELECT envelope::text FROM progress_source_facts ORDER BY source_seq", String::class.java))
            .isEqualTo(facts)
        owner.execute("CREATE TABLE private_table(id bigint)")
        owner.execute("CREATE SEQUENCE private_sequence")
        assertThat(db.queryForObject("SELECT has_table_privilege('private_table','SELECT')", Boolean::class.java)).isFalse()
        assertThat(db.queryForObject("SELECT has_sequence_privilege('private_sequence','USAGE')", Boolean::class.java)).isFalse()
    }

    companion object { @Container @JvmStatic val postgres=PostgreSQLContainer("postgres:18-alpine") }
}
