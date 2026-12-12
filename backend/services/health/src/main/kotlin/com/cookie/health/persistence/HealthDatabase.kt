package com.cookie.health.persistence

import com.cookie.health.HealthFailure
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

@Component
class HealthDatabase(val jdbc: JdbcTemplate, val transactions: TransactionTemplate, metrics: MeterRegistry? = null) {
    private val duplicates = metrics?.counter("cookie.health.inbox.duplicates")

    fun firstDelivery(consumer: String, event: UUID, type: String): Boolean {
        val inserted = jdbc.update(
            "INSERT INTO inbox_events(consumer_name,event_id,event_type) VALUES (?,?,?) ON CONFLICT DO NOTHING",
            consumer, event, type,
        )
        if (inserted == 0) duplicates?.increment()
        return inserted == 1
    }

    fun lock(account: UUID, shared: Boolean = false) {
        val lock = if (shared) "pg_advisory_xact_lock_shared" else "pg_advisory_xact_lock"
        jdbc.query("SELECT $lock(hashtextextended(?,0))", { _ -> }, account.toString())
    }

    fun deleted(account: UUID): Boolean = jdbc.queryForObject(
        "SELECT EXISTS(SELECT 1 FROM account_tombstones WHERE user_id=?)", Boolean::class.java, account,
    ) == true

    fun <T : Any> forAccount(account: UUID, write: Boolean = false, action: () -> T): T =
        requireNotNull(transactions.execute {
            lock(account, shared = !write)
            if (deleted(account)) throw HealthFailure("NOT_FOUND", 404)
            action()
        })

    fun ready(): Boolean =
        jdbc.queryForObject(
            """SELECT EXISTS(SELECT w.measurement_offset_minutes, w.measurement_local_date, s.active_count,
                       o.correlation_id, o.causation_id
                FROM account_tombstones, assessment_executions, weight_measurements w, connection_summaries s,
                     outbox_events o WHERE false)""",
            Boolean::class.java,
        ) == false
}
