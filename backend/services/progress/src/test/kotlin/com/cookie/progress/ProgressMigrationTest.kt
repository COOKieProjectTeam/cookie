package com.cookie.progress

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.util.UUID

@Tag("integration")
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProgressMigrationTest {
    private val user = UUID.randomUUID()
    private val other = UUID.randomUUID()
    private val event = UUID.randomUUID()
    private lateinit var owner: JdbcTemplate
    private lateinit var runtime: JdbcTemplate
    private var readableOnOldSchema = false

    @BeforeAll
    fun upgrade() {
        val source = DriverManagerDataSource(pg.jdbcUrl, pg.username, pg.password)
        owner = JdbcTemplate(source)
        owner.execute("CREATE ROLE progress_app LOGIN PASSWORD 'local-integration'")
        Flyway.configure().dataSource(source).target("4").load().migrate()
        val app = DriverManagerDataSource(pg.jdbcUrl, "progress_app", "local-integration")
        val store = ProgressStore(JdbcTemplate(app), TransactionTemplate(DataSourceTransactionManager(app)),
            tools.jackson.databind.json.JsonMapper.builder().build())
        val gate = ProgressEvidenceGate(store)
        val epoch = java.time.Instant.parse("2026-11-18T00:00:00Z")
        try {
            gate.inspect { ProgressEvidenceGate.BrokerState(epoch, epoch, ProgressEvidenceGate.Sample(1, 0, 0), 0, 0, 0) }
        } catch (_: DataAccessException) {
            // New evidence fields must be available before a monitor can certify reads.
        }
        readableOnOldSchema = gate.ready()
        owner.update("INSERT INTO progress_accounts(user_id) VALUES (?), (?)", user, other)
        owner.update("INSERT INTO source_cursors VALUES (?, 'user', 3)", user)
        owner.update("INSERT INTO source_requests VALUES (?, 'user:replay:3', now())", user)
        owner.update("INSERT INTO calendar_days VALUES (?, '2026-11-18', 'UTC', 'OPEN', '2026-11-18', '2026-11-19', 1, 2)", user)
        owner.update("INSERT INTO notification_versions VALUES (?, '2026-11-18', 'UTC', 1, '{}')", user)
        owner.update("INSERT INTO inbox_events(event_id) VALUES (?)", event)
        owner.update("INSERT INTO outbox_events(event_id,user_id,subject,envelope) VALUES (?,?,'test','{}')", event, user)
        owner.update("INSERT INTO message_quarantine(stream_sequence,reason,event_hash) VALUES (7,'bad','legacy')")
        owner.execute("GRANT DELETE ON account_tombstones TO PUBLIC")
        owner.execute("GRANT CREATE ON SCHEMA public TO progress_app")
        Flyway.configure().dataSource(source).load().migrate()
        owner.execute("CREATE TABLE after_upgrade(id int)")
        owner.execute("GRANT UPDATE ON calendar_days TO progress_app")
        // The hook must refuse unsafe grants. Roll back each fixture as the
        // database operator instead of rewriting another role's privileges.
        val transactions = TransactionTemplate(DataSourceTransactionManager(source))
        assertThatThrownBy {
            transactions.executeWithoutResult {
                owner.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT ALL ON TABLES TO PUBLIC, progress_app")
                owner.execute("SELECT progress_apply_runtime_grants()")
            }
        }.isInstanceOf(DataAccessException::class.java).hasStackTraceContaining("Review owner default table privileges")
        assertThatThrownBy {
            transactions.executeWithoutResult {
                owner.execute("CREATE ROLE progress_legacy")
                owner.execute("GRANT progress_legacy TO progress_app")
                owner.execute("GRANT DELETE ON account_tombstones TO progress_legacy")
                owner.execute("SELECT progress_apply_runtime_grants()")
            }
        }.isInstanceOf(DataAccessException::class.java).hasStackTraceContaining("Review inherited Progress runtime privileges")
        owner.execute("SELECT progress_apply_runtime_grants()")
        owner.execute("CREATE TABLE after_provision(id int)")
        runtime = JdbcTemplate(DriverManagerDataSource(pg.jdbcUrl, "progress_app", "local-integration"))
    }

    @Test
    fun anOldSchemaCannotMakeTheNewBinaryReady() {
        assertThat(readableOnOldSchema).isFalse()
    }

    @Test
    fun runtimeMayNotBypassTheDeletionGuard() {
        val transactions = TransactionTemplate(DataSourceTransactionManager(owner.dataSource!!))
        assertThatThrownBy {
            transactions.executeWithoutResult { tx ->
                tx.setRollbackOnly()
                owner.execute("ALTER ROLE progress_app BYPASSRLS")
                owner.execute("SELECT progress_apply_runtime_grants()")
            }
        }.isInstanceOf(DataAccessException::class.java).hasStackTraceContaining("Review inherited Progress runtime privileges")
    }

    @Test
    fun inheritedPrivilegesCannotRemoveEvidenceOrChangeCalendarOwnership() {
        val transactions = TransactionTemplate(DataSourceTransactionManager(owner.dataSource!!))
        for (privilege in listOf("TRUNCATE ON account_tombstones", "DELETE ON day_results",
            "DELETE ON progress_broker_checkpoint", "UPDATE(zone_id) ON calendar_days", "UPDATE(user_id) ON source_requests")) {
            assertThatThrownBy {
                transactions.executeWithoutResult { tx ->
                    tx.setRollbackOnly()
                    owner.execute("CREATE ROLE progress_legacy")
                    owner.execute("GRANT progress_legacy TO progress_app")
                    owner.execute("GRANT $privilege TO progress_legacy")
                    owner.execute("SELECT progress_apply_runtime_grants()")
                }
            }.describedAs(privilege).isInstanceOf(DataAccessException::class.java)
                .hasStackTraceContaining("Review inherited Progress runtime privileges")
        }
    }

    @Test
    fun grantsAllowProjectionUpdatesButProtectAccountAndCalendarKeys() {
        for (table in listOf("source_cursors", "source_requests", "calendar_days", "notification_versions")) {
            assertThatThrownBy { runtime.update("UPDATE $table SET user_id=? WHERE user_id=?", other, user) }
                .isInstanceOf(DataAccessException::class.java).hasRootCauseMessage("ERROR: permission denied for table $table")
        }
        assertThatThrownBy { runtime.update("UPDATE calendar_days SET closes_at=closes_at + interval '1 hour'") }
            .isInstanceOf(DataAccessException::class.java)
        assertThat(runtime.update("UPDATE source_cursors SET applied_through=4 WHERE user_id=? AND applied_through=3", user)).isOne()
        assertThat(runtime.update("UPDATE source_requests SET last_requested_at=now() WHERE user_id=?", user)).isOne()
        assertThat(runtime.update("UPDATE calendar_days SET state='CLOSING',goal_seq=3 WHERE user_id=?", user)).isOne()
        assertThat(runtime.update("UPDATE notification_versions SET version=2,payload='{}' WHERE user_id=?", user)).isOne()
    }

    @Test
    fun staleSchemaTableAndDefaultGrantsCannotBypassTheRuntimePolicy() {
        for (statement in listOf("DELETE FROM account_tombstones", "CREATE TABLE unexpected(id int)",
            "SELECT * FROM after_upgrade", "SELECT * FROM after_provision", "SELECT progress_apply_runtime_grants()")) {
            assertThatThrownBy { runtime.execute(statement) }.describedAs(statement).isInstanceOf(DataAccessException::class.java)
        }
    }

    @Test
    fun distinctStreamEpochsRetainIndependentQuarantineRecords() {
        for (epoch in listOf("2026-11-18", "2026-11-19", "2026-11-19")) {
            runtime.update("""INSERT INTO message_quarantine(stream_created_at,stream_sequence,reason,event_hash)
                VALUES (?::timestamptz,7,'bad',?) ON CONFLICT DO NOTHING""", epoch, epoch)
        }
        assertThat(runtime.queryForList(
            "SELECT event_hash FROM message_quarantine WHERE stream_sequence=7 ORDER BY stream_created_at", String::class.java,
        )).containsExactly("legacy", "2026-11-18", "2026-11-19")
    }

    @Test
    fun existingInboxAndOutboxKeepTheirIdentityAndGainOperationalMetadata() {
        assertThat(runtime.queryForMap("SELECT consumer_name,event_type FROM inbox_events WHERE event_id=?", event))
            .containsEntry("consumer_name", "progress-v1").containsEntry("event_type", "unknown")
        assertThat(runtime.update("UPDATE outbox_events SET last_error='publish_failed' WHERE event_id=? AND last_error IS NULL", event)).isOne()
        assertThatThrownBy { runtime.update("UPDATE outbox_events SET envelope='{}'") }.isInstanceOf(DataAccessException::class.java)
    }

    @Test
    fun cascadeLookupUsesAnIndexEvenForPublishedMessages() {
        owner.execute("""WITH accounts AS (
            INSERT INTO progress_accounts(user_id) SELECT gen_random_uuid() FROM generate_series(1,10000) RETURNING user_id
        ) INSERT INTO outbox_events(event_id,user_id,subject,envelope,published_at)
          SELECT gen_random_uuid(),user_id,'test','{}',now() FROM accounts""")
        owner.execute("ANALYZE outbox_events")
        val plan = runtime.queryForList(
            "EXPLAIN (ANALYZE, BUFFERS) SELECT event_id FROM outbox_events WHERE user_id=?", String::class.java, user,
        ).joinToString("\n")
        assertThat(plan).contains("Index Cond:", "user_id").doesNotContain("Seq Scan")
    }

    companion object {
        @Container @JvmStatic val pg = PostgreSQLContainer("postgres:18-alpine")
    }
}
