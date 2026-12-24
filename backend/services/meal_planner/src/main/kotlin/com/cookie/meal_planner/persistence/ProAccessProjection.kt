package com.cookie.meal_planner.persistence

import com.cookie.meal_planner.MealPlannerFailure
import com.cookie.meal_planner.application.PlanningEntitlementProvider
import com.cookie.meal_planner.application.PlanningPeriod
import com.cookie.meal_planner.application.ProStatus
import com.cookie.meal_planner.config.MealPlannerProperties
import org.springframework.stereotype.Repository
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Caller holds the account lock. A cycle rollover cannot overwrite subscription state. */
internal fun MealPlannerDatabase.currentPeriod(account: UUID): PlanningPeriod? = jdbc.query(
    """SELECT * FROM subscription_periods WHERE account_id=? AND status<>'CLOSED'""",
    { rs, _ ->
        fun time(field: String) = rs.getTimestamp(field).toInstant().plusNanos(rs.getLong(field+"_submicro_ns"))
        PlanningPeriod(account,rs.getObject("period_id",UUID::class.java),time("valid_from"),
            time("valid_until"),rs.getLong("revision"),ProStatus.valueOf(rs.getString("status")))
    },account
).singleOrNull()

@Repository
class ProAccessProjection(
    private val db: MealPlannerDatabase, private val jobs: GenerationJobs, private val clock: Clock,
    private val settings: MealPlannerProperties,
) : PlanningEntitlementProvider {
    private val sql get() = db.jdbc

    override fun period(account: UUID): PlanningPeriod? {
        // A database restored from dev must never enable paid operations in production.
        if (settings.fixtureOrigin.isBlank()) throw MealPlannerFailure("ENTITLEMENT_UNAVAILABLE",503)
        return db.forAccount(account) { listOfNotNull(db.currentPeriod(account)) }.singleOrNull()
    }

    /** Apply one trusted full snapshot. Version ordering is per account, including after a revocation. */
    fun accept(snapshot: PlanningPeriod) {
        val account = snapshot.accountId
        db.forAccount(account,true) {
            val current = db.currentPeriod(account)
            if (current != null) {
                if (snapshot.revision < current.revision || snapshot == current) return@forAccount
                if (snapshot.revision == current.revision) conflict("INPUT_CHANGED")
                // A future activation cannot displace today's access. Retry at its effective time.
                if (snapshot.status == ProStatus.ACTIVE && snapshot.validFrom > clock.instant() &&
                    current.covers(clock.instant())) conflict("INPUT_CHANGED")
                // A skipped revocation can leave the previous paid-through date in the future.
                // Only the start of uninterrupted access survives a continuous renewal.
                if (current.status != ProStatus.REVOKED &&
                    (snapshot.status == ProStatus.REVOKED || current.validFrom != snapshot.validFrom)) {
                    jobs.close(account,true)
                }
                if (snapshot.subscriptionPeriodId != current.subscriptionPeriodId)
                    sql.update("UPDATE subscription_periods SET status='CLOSED' WHERE account_id=? AND period_id=?",
                        account,current.subscriptionPeriodId)
            } else {
                sql.update("INSERT INTO planner_accounts(account_id) VALUES(?) ON CONFLICT DO NOTHING",account)
            }
            record(snapshot)
            sql.update("""UPDATE planning_cycles SET period_id=?,version=version+1
                WHERE account_id=? AND status<>'CLOSED' AND period_id<>?""",
                snapshot.subscriptionPeriodId,account,snapshot.subscriptionPeriodId)
            if (snapshot.status == ProStatus.EXPIRED) jobs.expireJobs(account)
        }
    }

    private fun record(p: PlanningPeriod) {
        fun timestamp(time: Instant) = Timestamp.from(time.truncatedTo(ChronoUnit.MICROS))
        val affected = sql.update("""INSERT INTO subscription_periods AS s
            (account_id,period_id,valid_from,valid_until,revision,status,valid_from_submicro_ns,valid_until_submicro_ns,check_after)
            VALUES(?,?,?,?,?,?,?,?,?)
            ON CONFLICT(account_id,period_id) DO UPDATE SET valid_from=excluded.valid_from,
                valid_from_submicro_ns=excluded.valid_from_submicro_ns,valid_until=excluded.valid_until,
                valid_until_submicro_ns=excluded.valid_until_submicro_ns,revision=excluded.revision,
                status=excluded.status,check_after=excluded.check_after
            WHERE s.revision<excluded.revision""",p.accountId,p.subscriptionPeriodId,timestamp(p.validFrom),
            timestamp(p.validUntil),p.revision,p.status.name,p.validFrom.nano%1000,p.validUntil.nano%1000,
            timestamp(maxOf(clock.instant(),p.validFrom)))
        if (affected != 1) conflict("INPUT_CHANGED")
    }

    /** Indexed discovery. Claim under the account lock just before dispatch, never during HTTP. */
    fun dueAccounts(): List<UUID> {
        val now = clock.instant()
        val at = Timestamp.from(now.truncatedTo(ChronoUnit.MICROS))
        return sql.queryForList("""SELECT account_id FROM subscription_periods
            WHERE status='ACTIVE' AND check_after<=?
            AND (valid_from,valid_from_submicro_ns)<=(?,?)
            AND (valid_until,valid_until_submicro_ns)>(?,?)
            ORDER BY check_after,account_id LIMIT 64""",UUID::class.java,at,at,now.nano%1000,at,now.nano%1000).requireNoNulls()
    }

    fun claimDue(account: UUID): PlanningPeriod? = db.forAccount(account,true) {
        val now = clock.instant()
        val p = db.currentPeriod(account)
        if (p == null || !p.covers(now)) return@forAccount emptyList()
        // A crash, incomplete profile or transient failure becomes eligible for another bounded pass.
        val claimed = sql.update("""UPDATE subscription_periods SET check_after=?
            WHERE account_id=? AND status='ACTIVE' AND check_after<=?""",
            Timestamp.from(now.plusSeconds(60).truncatedTo(ChronoUnit.MICROS)),
            account,Timestamp.from(now.truncatedTo(ChronoUnit.MICROS)))
        if (claimed == 1) listOf(p) else emptyList()
    }.singleOrNull()
}

/** Compare under the account lock on both sides of the remote User read. */
internal fun MealPlannerDatabase.calendarSignal(account: UUID): Long =
    jdbc.queryForObject("SELECT calendar_signal FROM subscription_periods WHERE account_id=? AND status='ACTIVE'",
        Long::class.java,account)!!

/** Called only under the account lock, after checking the snapshot or publication fence. */
internal fun MealPlannerDatabase.wakeAt(account: UUID, at: Instant) {
    jdbc.update("UPDATE subscription_periods SET check_after=? WHERE account_id=? AND status='ACTIVE'",
        Timestamp.from(at),account)
}
