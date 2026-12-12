package com.cookie.identity.persistence

import com.cookie.identity.domain.Account
import com.cookie.identity.domain.AccountDeletionRequest
import com.cookie.identity.domain.CanonicalEmail
import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.MigrationVersion
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.images.builder.Transferable
import org.testcontainers.postgresql.PostgreSQLContainer
import java.nio.file.Files
import java.nio.file.Path
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.UUID

@Tag("integration")
class IdentityRuntimePrivilegesIntegrationTest {
    @ParameterizedTest(name = "legacy V006 upgrade = {0}")
    @ValueSource(booleans = [false, true])
    fun `runtime can process a pending deletion but cannot erase its evidence or alter migration metadata`(
        upgrade: Boolean,
    ) {
        val init = Path.of("../../../deploy/production/scripts/postgres-init-identity.sh")
        // Podman mounts /run after copying Testcontainers fixtures. Relocate just the secret mount.
        val script = Files.readString(init).replace("/run/secrets/", "/tmp/")
        val argvGuard = """
            #!/bin/sh
            psql() {
                for arg do
                    case "${'$'}arg" in *test-credential-*) echo 'credential in psql argv' >&2; exit 1 ;; esac
                done
                command psql "$@"
            }
            . /tmp/init-identity.sh
        """.trimIndent()
        val appPassword = "test-credential-${UUID.randomUUID()}"
        val migrationPassword = "test-credential-${UUID.randomUUID()}"
        PostgreSQLContainer("postgres:18.6")
            .withDatabaseName("identity")
            .withUsername("postgres")
            .withCopyToContainer(Transferable.of(appPassword), "/tmp/postgres-identity-password")
            .withCopyToContainer(Transferable.of(migrationPassword), "/tmp/postgres-identity-migration-password")
            .withCopyToContainer(Transferable.of(script), "/tmp/init-identity.sh")
            .withCopyToContainer(Transferable.of(argvGuard, "755".toInt(8)), "/docker-entrypoint-initdb.d/10-identity.sh")
            .use { postgres ->
                postgres.start()
                val admin = JdbcTemplate(DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password))
                val owner = DriverManagerDataSource(postgres.jdbcUrl, "identity_migrator", migrationPassword)
                val app = DriverManagerDataSource(postgres.jdbcUrl, "identity_app", appPassword)
                val migrator = JdbcTemplate(owner)
                val runtime = JdbcTemplate(app)
                val transactions = TransactionTemplate(DataSourceTransactionManager(app))
                val accounts = JdbcAccountRepository(runtime)
                val ledger = JdbcAccountDeletionRequestRepository(runtime)
                val outbox = JdbcOutboxRepository(runtime)
                val request = AccountDeletionRequest.start(
                    UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), Instant.parse("2025-01-01T00:00:00Z"),
                ).request

                admin.execute("CREATE ROLE other_component")
                if (upgrade) {
                    // Existing volumes keep the original init script's broad grants and PUBLIC defaults.
                    migrator.execute("GRANT CONNECT, TEMP ON DATABASE identity TO PUBLIC")
                    migrator.execute("GRANT USAGE ON SCHEMA public TO PUBLIC")
                    migrator.execute(
                        "ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO identity_app",
                    )
                    migrator.execute(
                        "ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT USAGE, SELECT, UPDATE ON SEQUENCES TO identity_app",
                    )
                    Flyway.configure().dataSource(owner).target(MigrationVersion.fromVersion("6")).load().migrate()
                } else {
                    Flyway.configure().dataSource(owner).load().migrate()
                }

                transactions.executeWithoutResult {
                    val registered = Account.register(
                        request.accountId, CanonicalEmail.parse("user@example.ru"), "synthetic-hash", request.requestedAt,
                    )
                    accounts.add(registered.account)
                    val account = requireNotNull(accounts.findByIdForUpdate(request.accountId))
                    account.requestDeletion(request.requestedAt)
                    accounts.save(account)
                    ledger.add(request)
                }
                if (upgrade) Flyway.configure().dataSource(owner).load().migrate()

                JdbcRateLimitRepository(runtime).consume("synthetic:role", Duration.ofMinutes(1))
                assertThat(ledger.findByAccountId(request.accountId)?.id).isEqualTo(request.id)
                transactions.executeWithoutResult { assertThat(outbox.reconcilePendingDeletions()).isEqualTo(1) }
                val record = outbox.claim(1, Duration.ofSeconds(30), UUID.randomUUID()).single()
                assertThat(record.aggregateId).isEqualTo(request.accountId.toString())
                assertThat(outbox.markPublished(record.eventId, record.claimId)).isTrue()
                assertThat(outbox.deletePublishedBefore(request.requestedAt.plusSeconds(1), 1)).isEqualTo(1)

                migrator.execute("CREATE TABLE future_metadata(id integer)")
                migrator.execute("CREATE SEQUENCE future_sequence")
                app.connection.use { connection ->
                    connection.createStatement().use { statement ->
                        listOf(
                            "DELETE FROM account_deletion_requests",
                            "UPDATE account_deletion_requests SET requested_at = now()",
                            "UPDATE outbox_events SET payload = '{}'::jsonb",
                            "DELETE FROM email_credentials",
                            "UPDATE email_credentials SET password_hash = 'changed'",
                            "DELETE FROM flyway_schema_history",
                            "INSERT INTO future_metadata VALUES (1)",
                            "SELECT nextval('future_sequence')",
                            "CREATE TEMPORARY TABLE scratch(id integer)",
                        ).forEach { sql ->
                            val failure = assertThrows<SQLException>(sql) { statement.execute(sql) }
                            assertThat(failure.sqlState).describedAs(sql).isEqualTo("42501")
                        }
                    }
                }
                assertThat(
                    migrator.queryForObject(
                        "SELECT has_database_privilege('other_component', current_database(), 'CONNECT')",
                        Boolean::class.java,
                    ),
                ).isFalse()
            }
    }
}
