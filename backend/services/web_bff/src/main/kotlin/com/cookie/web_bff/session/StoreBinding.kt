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
                   SELECT 1 FROM (VALUES ('web_bff.sessions'), ('web_bff.login_intents')) AS stores(name)
                   WHERE NOT has_table_privilege(name, 'SELECT')
                      OR NOT has_table_privilege(name, 'INSERT')
                      OR NOT has_table_privilege(name, 'UPDATE')
                      OR NOT has_table_privilege(name, 'DELETE')
                      OR has_table_privilege(name, 'TRUNCATE, REFERENCES, TRIGGER')
               )
            """.trimIndent(),
            Boolean::class.java,
        ) == true
    } catch (_: DataAccessException) {
        false
    }
}
