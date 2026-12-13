package com.cookie.meal_planner.persistence

import com.cookie.meal_planner.MealPlannerFailure
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

@Component
class MealPlannerDatabase(
    val jdbc: JdbcTemplate, val transactions: TransactionTemplate,
    val metrics: io.micrometer.core.instrument.MeterRegistry = io.micrometer.core.instrument.simple.SimpleMeterRegistry(),
) {
    fun <T : Any> transact(action: () -> T): T {
        val start = System.nanoTime()
        try {
            return requireNotNull(transactions.execute { action() })
        } catch (failure: RuntimeException) {
            metrics.counter("cookie.meal_planner.db.transaction.failures").increment()
            throw failure
        } finally {
            metrics.timer("cookie.meal_planner.db.transaction.duration")
                .record(System.nanoTime()-start,java.util.concurrent.TimeUnit.NANOSECONDS)
        }
    }

    fun lock(account: UUID, shared: Boolean = false) {
        val lock = if (shared) "pg_advisory_xact_lock_shared" else "pg_advisory_xact_lock"
        jdbc.query("SELECT $lock(hashtextextended(?,0))", { _ -> }, account.toString())
    }

    fun deleted(account: UUID): Boolean = jdbc.queryForObject(
        "SELECT EXISTS(SELECT 1 FROM account_tombstones WHERE account_id=?)", Boolean::class.java, account,
    ) == true

    fun <T : Any> forAccount(account: UUID, write: Boolean = false, action: () -> T): T =
        transact {
            lock(account, shared = !write)
            if (deleted(account)) throw MealPlannerFailure("NOT_FOUND", 404)
            jdbc.execute("SELECT pg_advisory_xact_lock_shared(91,3)")
            if (!deliverySafe()) throw MealPlannerFailure("RECONCILIATION_REQUIRED",503)
            action()
        }

    fun deliverySafe(): Boolean = jdbc.queryForObject(
        """SELECT NOT blocked AND checked_at IS NOT NULL AND checked_at >= clock_timestamp() - interval '5 minutes'
           FROM meal_planner_delivery_guard WHERE singleton""",Boolean::class.java)==true

    fun ready() = jdbc.queryForObject("SELECT public.meal_planner_privileges_ok(current_user)",
        Boolean::class.java)==true && deliverySafe()
}
