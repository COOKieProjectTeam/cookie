package com.cookie.food_catalog.security

import com.cookie.food_catalog.application.Access
import com.cookie.food_catalog.domain.CatalogFailure
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

@Component
class AccountAccess(val jdbc: JdbcTemplate, val tx: TransactionTemplate,
    registry: io.micrometer.core.instrument.MeterRegistry) : Access {
    private val latency = registry.timer("cookie.catalog.access.duration")
    fun lock(user: UUID) {
        jdbc.query("SELECT pg_advisory_xact_lock(?)", { rs, _ -> rs.getObject(1) },
            user.mostSignificantBits xor user.leastSignificantBits)
    }
    override fun check(user: UUID) {
        latency.record(Runnable {
            tx.executeWithoutResult {
                lock(user)
                if (jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM account_tombstones WHERE user_id=?)",
                        Boolean::class.java, user) == true) throw CatalogFailure("ACCOUNT_DELETED", 403)
            }
        })
    }
    fun ready() = runCatching {
        jdbc.queryForObject("""SELECT bool_and(has_table_privilege(current_user,t,'SELECT')
            AND has_table_privilege(current_user,t,'INSERT')) FROM unnest(
            ARRAY['account_tombstones','inbox_events','message_quarantine']) t""", Boolean::class.java) == true
    }.getOrDefault(false)
}
