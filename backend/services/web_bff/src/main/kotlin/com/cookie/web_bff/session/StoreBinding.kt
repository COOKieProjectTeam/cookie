package com.cookie.web_bff.session

import org.flywaydb.core.Flyway
import org.flywaydb.core.api.output.MigrateResult
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import java.util.Base64
import javax.crypto.spec.SecretKeySpec
import javax.sql.DataSource

/** The migration owner receives only the realm-specific verifier, never the API's key. */
class StoreBinding private constructor(private val realm: String, private val verifier: String) {
    init {
        require(realm == "site" || realm == "admin")
        require(verifier.matches(Regex("[A-Za-z0-9_-]{43}"))) { "Invalid store verifier" }
    }

    constructor(realm: String, origin: String, master: ByteArray) : this(
        realm,
        Base64.getUrlEncoder().withoutPadding().encodeToString(
            SecretKeySpec(master, "HmacSHA256").mac("web-bff/v1/$realm/$origin/binding"),
        ),
    )

    companion object {
        fun provisioned(realm: String, binding: String): StoreBinding {
            require(binding.substringBefore(':') == realm && ':' in binding) { "Unexpected store realm" }
            return StoreBinding(realm, binding.substringAfter(':'))
        }
    }

    internal val bootstrap: String get() = "$realm:$verifier"

    fun migrate(owner: DataSource): MigrateResult {
        val db = JdbcTemplate(owner)
        // A pre-V002 volume has no bootstrap setting. Its first migration pins the existing dev key.
        check(db.queryForObject(
            """SELECT current_database() = ?
               AND coalesce(current_setting('web_bff.bootstrap_binding', true) = ?, true)""",
            Boolean::class.java, "web_bff_$realm", bootstrap,
        ) == true) { "Migration database does not match the provisioned Web BFF instance" }
        if (db.queryForObject("SELECT to_regclass('web_bff.store_binding') IS NOT NULL", Boolean::class.java) == true) {
            check(matches(db)) { "Cannot replace an existing Web BFF store binding" }
        }
        val result = Flyway.configure().dataSource(owner)
            .placeholders(mapOf("storeRealm" to realm, "storeVerifier" to verifier))
            .load().migrate()
        check(matches(db)) { "Web BFF migration did not establish the expected binding" }
        return result
    }

    private fun matches(db: JdbcTemplate) = db.queryForObject(
        """SELECT EXISTS (
               SELECT 1 FROM web_bff.store_binding
               WHERE realm = ? AND key_verifier = ? AND current_database() = 'web_bff_' || realm
           )""", Boolean::class.java, realm, verifier,
    ) == true

    fun requireReady(db: JdbcTemplate) {
        check(ready(db)) { "Web BFF requires its own bound database and a restricted web_bff_app role" }
    }

    fun ready(db: JdbcTemplate): Boolean = try {
        matches(db) && db.queryForObject(
            """
            SELECT current_user = 'web_bff_app'
               AND NOT has_database_privilege(current_database(), 'CREATE')
               AND NOT has_schema_privilege('public', 'CREATE')
               AND NOT has_schema_privilege('web_bff', 'CREATE')
               AND has_schema_privilege('web_bff', 'USAGE')
               AND NOT has_table_privilege('web_bff.store_binding', 'INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER')
               AND NOT EXISTS (
                   SELECT 1 FROM (VALUES ('web_bff.sessions'), ('web_bff.login_intents'),
                       ('web_bff.email_changes'), ('web_bff.locale_commands'),
                       ('web_bff.deletion_receipts'), ('web_bff.activations')) AS stores(name)
                   WHERE NOT has_table_privilege(name, 'SELECT')
                      OR NOT has_table_privilege(name, 'INSERT')
                      OR NOT has_table_privilege(name, 'UPDATE')
                      OR NOT has_table_privilege(name, 'DELETE')
                      OR has_table_privilege(name, 'TRUNCATE, REFERENCES, TRIGGER')
               )
               AND NOT EXISTS (
                   SELECT 1 FROM (VALUES ('web_bff.account_tombstones'), ('web_bff.inbox_events'),
                       ('web_bff.message_quarantine')) AS evidence(name)
                   WHERE has_table_privilege(name, 'SELECT') IS DISTINCT FROM ?
                      OR has_table_privilege(name, 'INSERT') IS DISTINCT FROM ?
                      OR has_table_privilege(name, 'UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER')
               )
               -- Probe the runtime contract without access to the owner's migration history.
               AND NOT EXISTS (
                   SELECT 1 FROM (VALUES
                       ('web_bff.sessions', 'account_id'), ('web_bff.sessions', 'sid'),
                       ('web_bff.sessions', 'created_at'), ('web_bff.sessions', 'email_generation'),
                       ('web_bff.deletion_receipts', 'missing_since'), ('web_bff.deletion_receipts', 'completed'),
                       ('web_bff.deletion_receipts', 'last_checked_at'), ('web_bff.activations', 'unresolved_confirmations')
                   ) AS required(name, col)
                   WHERE has_column_privilege(name, col, 'SELECT') IS NOT TRUE
               )
               AND NOT EXISTS (
                   SELECT FROM (VALUES ('SELECT'), ('INSERT'), ('UPDATE'), ('DELETE')) AS rights(permission)
                   WHERE has_table_privilege('web_bff.receipt_limits', permission) IS DISTINCT FROM ?
               )
               AND NOT has_table_privilege('web_bff.receipt_limits', 'TRUNCATE, REFERENCES, TRIGGER')
               AND NOT EXISTS (
                   SELECT 1 FROM (VALUES ('web_bff.sessions'::regclass, 'guard_session_account'),
                       ('web_bff.deletion_receipts'::regclass, 'guard_receipt_account')) AS guards(rel, name)
                   WHERE NOT EXISTS (SELECT FROM pg_catalog.pg_trigger
                       WHERE tgrelid = guards.rel AND tgname = guards.name AND tgenabled IN ('O', 'A'))
               )
            """.trimIndent(),
            Boolean::class.java, realm == "site", realm == "site", realm == "site",
        ) == true
    } catch (_: DataAccessException) {
        false
    }
}
