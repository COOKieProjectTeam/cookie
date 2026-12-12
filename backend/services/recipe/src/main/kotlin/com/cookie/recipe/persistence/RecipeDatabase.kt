package com.cookie.recipe.persistence

import com.cookie.recipe.RecipeFailure
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

@Component
class RecipeDatabase(val jdbc: JdbcTemplate, val transactions: TransactionTemplate) {
    fun lock(account: UUID, shared: Boolean = false) {
        val lock = if (shared) "pg_advisory_xact_lock_shared" else "pg_advisory_xact_lock"
        jdbc.query("SELECT $lock(hashtextextended(?,0))", { _ -> }, account.toString())
    }

    fun deleted(account: UUID): Boolean = jdbc.queryForObject(
        "SELECT EXISTS(SELECT 1 FROM account_tombstones WHERE account_id=?)", Boolean::class.java, account,
    ) == true

    fun <T : Any> forAccount(account: UUID, write: Boolean = false, action: () -> T): T =
        requireNotNull(transactions.execute {
            lock(account, shared = !write)
            if (deleted(account)) throw RecipeFailure("NOT_FOUND", 404)
            action()
        })

    fun revision(): String {
        jdbc.query("SELECT pg_advisory_xact_lock_shared(91,1)", { _ -> })
        return jdbc.queryForObject("SELECT revision FROM catalog_state", Long::class.java).toString()
    }

    fun ready(): Boolean =
        jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM account_tombstones,ingredients,ingredient_aliases,inbox_events,recipe_versions,cooking_sessions WHERE false)", Boolean::class.java) == false
}
