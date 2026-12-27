package com.cookie.identity.persistence

import com.cookie.identity.application.EmailChallenge
import com.cookie.identity.application.EmailPurpose
import com.cookie.identity.application.EmailReceipt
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
import org.springframework.dao.DataAccessException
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

                val ownerId = migrator.queryForObject(
                    "SELECT provision_owner('create', 1, 'role-test', ?)", UUID::class.java, ByteArray(32),
                )
                transactions.executeWithoutResult {
                    runtime.queryForObject("SELECT id FROM admin_owners WHERE id = ? FOR UPDATE", UUID::class.java, ownerId)
                    runtime.update("INSERT INTO admin_owner_audit(owner_id, action) VALUES (?, 'login_denied')", ownerId)
                }
                assertLegacyFactorGuard(runtime, transactions)
                JdbcRateLimitRepository(runtime).consume("synthetic:role", Duration.ofMinutes(1))
                assertThat(ledger.findByAccountId(request.accountId)?.id).isEqualTo(request.id)
                transactions.executeWithoutResult { assertThat(outbox.reconcilePendingDeletions()).isEqualTo(1) }
                // Even a direct statement under the runtime role must leave pending work intact.
                app.connection.use { connection ->
                    connection.createStatement().use { statement ->
                        val denied = assertThrows<SQLException> {
                            statement.execute("DELETE FROM outbox_events WHERE published_at IS NULL")
                        }
                        assertThat(denied.sqlState).isEqualTo("42501")
                    }
                }
                val future = Instant.now().plus(Duration.ofDays(30))
                assertThat(outbox.deletePublishedBefore(future, 1)).isZero()
                val record = outbox.claim(1, Duration.ofSeconds(30), UUID.randomUUID()).single()
                assertThat(record.aggregateId).isEqualTo(request.accountId.toString())
                assertThat(outbox.markPublished(record.eventId, record.claimId)).isTrue()
                assertThat(outbox.deletePublishedBefore(request.requestedAt.plusSeconds(1), 1)).isEqualTo(1)

                // Ordinary published rows age from publication. A future cutoff cannot bypass retention.
                val event = UUID.randomUUID()
                transactions.executeWithoutResult {
                    outbox.insert(event, "account.activated", 1, "account", request.accountId.toString(),
                        "{}", request.requestedAt, null, null, null)
                }
                val ordinary = outbox.claim(1, Duration.ofSeconds(30), UUID.randomUUID()).single()
                assertThat(ordinary.eventId).isEqualTo(event)
                // A claimant cannot backdate publication or turn an ordinary event into a replay.
                app.connection.use { connection ->
                    connection.createStatement().use { statement ->
                        for (change in listOf(
                            "published_at = occurred_at, claim_id = NULL, claimed_until = NULL",
                            "replay_queued_at = statement_timestamp()",
                        )) {
                            val denied = assertThrows<SQLException> {
                                statement.execute("UPDATE outbox_events SET $change WHERE event_id = '$event'")
                            }
                            assertThat(denied.sqlState).isEqualTo("42501")
                        }
                    }
                }
                assertThat(outbox.markPublished(event, ordinary.claimId)).isTrue()
                assertThat(outbox.deletePublishedBefore(future, 1)).isZero()
                migrator.update("UPDATE outbox_events SET published_at = now() - interval '8 days' WHERE event_id = ?", event)
                assertThat(outbox.deletePublishedBefore(Instant.now().minus(Duration.ofDays(9)), 1)).isZero()
                assertThat(outbox.deletePublishedBefore(Instant.now().minus(Duration.ofDays(7)), 1)).isOne()
                assertEmailActionPrivileges(runtime, transactions, request.accountId)
                migrator.execute("CREATE TABLE future_metadata(id integer)")
                migrator.execute("CREATE SEQUENCE future_sequence")
                app.connection.use { connection ->
                    connection.createStatement().use { statement ->
                        listOf(
                            "UPDATE identity_runtime_config SET russian_domains_only = true",
                            "DELETE FROM identity_runtime_config",
                            "UPDATE account_deletion_requests SET status_secret_hash = NULL",
                            "DELETE FROM account_deletion_requests",
                            "UPDATE account_deletion_requests SET requested_at = now()",
                            "UPDATE outbox_events SET payload = '{}'::jsonb",
                            "UPDATE account_second_factors SET encrypted_seed = encrypted_seed",
                            "UPDATE account_recovery_codes SET verifier = verifier",
                            "DELETE FROM email_credentials",
                            "UPDATE email_credentials SET password_hash = 'changed'",
                            "UPDATE email_credentials SET email = 'changed@example.ru'",
                            "UPDATE email_credentials SET credential_version = 1",
                            "UPDATE identity_email_challenges SET expires_at = expires_at",
                            "UPDATE identity_email_challenges SET code_verifier = code_verifier",
                            "UPDATE identity_email_dispatches SET account_id = account_id",
                            "DELETE FROM flyway_schema_history",
                            "SELECT provision_owner('disable', 1, 'role-test', NULL)",
                            "UPDATE admin_owners SET enabled = true",
                            "UPDATE admin_owners SET login = 'replaced'",
                            "DELETE FROM admin_owners",
                            "INSERT INTO admin_owners(slot, login, enabled) VALUES(2, 'extra', false)",
                            "DELETE FROM admin_owner_audit",
                            "UPDATE admin_owner_audit SET action = 'login'",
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

    private fun assertEmailActionPrivileges(runtime: JdbcTemplate, transactions: TransactionTemplate, pending: UUID) {
        val accounts = JdbcAccountRepository(runtime)
        val outbox = JdbcOutboxRepository(runtime)
        val challenges = JdbcEmailChallengeStore(runtime)
        val email = CanonicalEmail.parse("mail-role@example.ru")
        val owner = UUID.randomUUID()
        val now = JdbcCurrentTimeProvider(runtime).now()
        val receipt = EmailReceipt(UUID.randomUUID(), now.plusSeconds(900))
        val signup = EmailChallenge(receipt, EmailPurpose.SIGNUP, email, null, null, null, "a".repeat(32), now)
        transactions.executeWithoutResult {
            challenges.issue(signup)
            outbox.insert(
                receipt.id, "notification.email.requested", 1, "email_action", receipt.id.toString(),
                "{}", now, null, null, null,
            )
        }
        val proof = requireNotNull(challenges.claimAttempt(receipt.id, EmailPurpose.SIGNUP))
        transactions.executeWithoutResult {
            accounts.lockRegistration(email)
            challenges.lockForCompletion(proof)
            accounts.add(Account.register(owner, email, "synthetic-hash", now).account)
            assertThat(runtime.queryForObject(
                "SELECT account_id FROM identity_email_dispatches WHERE event_id = ?", UUID::class.java, receipt.id,
            )).isEqualTo(owner)
            assertThat(challenges.version(owner)).isEqualTo(1L)
            val hash = "${'$'}argon2id${'$'}synthetic"
            AccountSettingsRepository(runtime).replacePassword(owner, 1, hash)
            assertThat(challenges.version(owner)).isEqualTo(2L)
            fun replace(id: UUID, version: Long) = runtime.queryForObject(
                "SELECT identity_replace_credential(?, ?, NULL, 'mail-changed@example.ru')",
                Boolean::class.java, id, version,
            )
            assertThat(replace(pending, 1)).isFalse()
            assertThat(replace(owner, 1)).isFalse()
            assertThat(replace(owner, 2)).isTrue()
            assertThat(challenges.version(owner)).isEqualTo(3L)
        }
        assertThat(challenges.claimAttempt(receipt.id, EmailPurpose.SIGNUP)).isNull()
    }

    private fun assertLegacyFactorGuard(runtime: JdbcTemplate, transactions: TransactionTemplate) {
        val accounts = JdbcAccountRepository(runtime)
        val factors = JdbcSecondFactorStore(runtime)
        val owner = UUID.randomUUID()
        val sid = UUID.randomUUID()
        val now = Instant.now()
        val verifier = ByteArray(32) { it.toByte() }
        val openSession = """INSERT INTO refresh_families
            (id, account_id, status, expires_at, created_at, last_activity_at)
            VALUES (?, ?, 'ACTIVE', now() + interval '30 days', now(), now())"""
        val requestDeletion = "UPDATE accounts SET status = 'DELETION_PENDING' WHERE id = ?"

        transactions.executeWithoutResult {
            accounts.add(Account.register(owner, CanonicalEmail.parse("factor@example.ru"), "test-hash", now).account)
            runtime.update(openSession, sid, owner)
            factors.start(owner, sid, ByteArray(48), now.plusSeconds(600))
            assertThat(factors.pending(owner, sid, now)).isNotNull()
            factors.activate(owner, sid, 1, now)
            factors.replaceRecoveryCodes(owner, listOf(verifier))
        }
        // A pre-upgrade writer has no marker. No proof should survive a commit.
        fun assertDenied(action: () -> Unit) {
            val failure = assertThrows<DataAccessException> { action() }
            assertThat((failure.mostSpecificCause as SQLException).sqlState).isEqualTo("42501")
        }
        assertDenied { runtime.update(openSession, UUID.randomUUID(), owner) }
        transactions.executeWithoutResult {
            accounts.findByIdForUpdate(owner)
            assertThat(factors.active(owner)?.lastAcceptedStep).isEqualTo(1L)
            factors.consumeStep(owner, 2)
            runtime.update(openSession, UUID.randomUUID(), owner)
        }
        assertDenied {
            runtime.update(
                """INSERT INTO account_deletion_requests(id, account_id, idempotency_key, status, requested_at)
                    VALUES (?, ?, ?, 'DELETION_PENDING', now())""",
                UUID.randomUUID(), owner, UUID.randomUUID(),
            )
        }
        for (rollback in listOf(true, false)) {
            assertDenied { runtime.update(requestDeletion, owner) }
            transactions.executeWithoutResult { transaction ->
                accounts.findByIdForUpdate(owner)
                assertThat(factors.consumeRecoveryCode(owner, verifier)).isTrue()
                runtime.update(requestDeletion, owner)
                assertThat(factors.enabled(owner)).isFalse()
                if (rollback) transaction.setRollbackOnly()
            }
            assertThat(factors.enabled(owner)).isEqualTo(rollback)
        }
    }
}
