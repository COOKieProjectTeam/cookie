package com.cookie.user.persistence

import com.cookie.contracts.calendar.CalendarPolicy
import com.cookie.contracts.calendar.OpenDay
import com.cookie.contracts.calendar.ZoneRevision
import com.cookie.user.domain.*
import java.time.*
import java.util.UUID

/** Caller holds the User account lock. A profile change without a commit proof cannot select a zone. */
internal fun JdbcUserStore.verifiedZones(user: UUID): List<ZoneRevision> {
    val ready = jdbc.queryForObject("""SELECT EXISTS (SELECT FROM progress_source_accounts
        WHERE user_id=? AND captured_seq=latest_seq AND NOT evidence_fault)""", Boolean::class.java, user)
    if (ready != true) throw UserFailure("CALENDAR_PENDING", 503)
    val history = jdbc.query("""SELECT DISTINCT ON (c.first_seq) f.envelope->'payload'->>'timezone',
        f.source_seq,c.committed_at FROM progress_source_facts f JOIN progress_source_commits c
        ON c.user_id=f.user_id AND f.source_seq BETWEEN c.first_seq AND c.last_seq
        WHERE f.user_id=? AND f.envelope->>'event_type'='user.profile.updated'
        ORDER BY c.first_seq,f.source_seq DESC""", { row, _ ->
        ZoneRevision(ZoneId.of(row.getString(1)), row.getLong(2), row.getObject(3, OffsetDateTime::class.java).toInstant())
    }, user)
    return history
}

internal fun JdbcUserStore.verifiedDay(user: UUID): OpenDay {
    return CalendarPolicy.current(verifiedZones(user), calendarNow()) ?: throw UserFailure("CALENDAR_PENDING", 503)
}

internal class CheatMonthSlots(
    private val store: JdbcUserStore,
    private val calendar: (UUID) -> OpenDay = store::verifiedDay,
) {
    private val db get() = store.jdbc

    fun requireSettled(user: UUID, day: LocalDate) {
        if (db.queryForObject("""SELECT EXISTS(SELECT FROM cheat_month_slots WHERE user_id=? AND
            calendar_month=? AND state='PENDING_CHANGE')""", Boolean::class.java, user, day.withDayOfMonth(1)) == true
        ) throw UserFailure("OVERRIDE_PENDING", 503)
    }

    /** Never hold the account lock or a JDBC connection while waiting for logical decoding. */
    fun <T : Any> confirm(user: UUID, key: UUID, operation: String, submit: () -> T): T {
        ensure(key.version() == 4 && key.variant() == 2)
        check(!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
        store.read(user) { Unit } // Bootstrap separately so capture can prove the first timezone.
        // Settle already closed slots before the command transaction. Its rejection must
        // not roll back consumption. A missing proof never frees an occupied slot.
        store.transactions.executeWithoutResult {
            store.lock(user)
            if (store.deleted(user)) throw UserFailure("ACCOUNT_DELETED", 403)
            val day = try { store.verifiedDay(user) } catch (_: UserFailure) { return@executeWithoutResult }
            db.update("""UPDATE cheat_month_slots SET state='SPENT',consumed_at=clock_timestamp(),version=version+1
                WHERE user_id=? AND state='RESERVED' AND override_date<?""", user, day.date)
        }
        val deadline = System.nanoTime() + 2_000_000_000L
        var result: T? = null
        while (true) {
            try {
                if (result == null) result = submit()
                val decision = store.read(user) {
                    db.query("""SELECT decision FROM override_changes WHERE user_id=? AND operation=? AND command_key=?""",
                        { row, _ -> row.getString(1) }, user, operation, key).singleOrNull() ?: "LEGACY"
                }
                when (decision) {
                    "APPLIED", "LEGACY" -> return result
                    "REJECTED" -> throw UserFailure("DAY_CLOSED", 409)
                    else -> throw UserFailure("OVERRIDE_PENDING", 503)
                }
            } catch (failure: UserFailure) {
                if (failure.status != 503 || System.nanoTime() >= deadline) throw failure
            }
            Thread.sleep(25)
        }
    }

    fun reserve(
        user: UUID, key: UUID, operation: String, date: LocalDate, target: LocalDate?, expected: Long? = null,
    ): DailyOverride {
        val open = calendar(user)
        if (date < open.date || (target != null && target < open.date)) throw UserFailure("DAY_CLOSED", 409)
        val old = store.loadOverride(user, date)
        if (target != date && old == null) throw UserFailure("OVERRIDE_NOT_FOUND", 404)
        if (expected != null && expected != old?.revision) throw UserFailure("VERSION_CONFLICT", 409)
        val change = store.newId()
        val months = listOfNotNull(date, target).map { it.withDayOfMonth(1) }.distinct().sorted()
        for (month in months) {
            // A spent or pending row is deliberately invisible to UPDATE under RLS.
            // Avoid ON CONFLICT DO UPDATE, which can fail its policy check before the WHERE filter.
            val reserved = db.update("""UPDATE cheat_month_slots
                SET state='PENDING_CHANGE',version=version+1,pending_change_id=?
                WHERE user_id=? AND calendar_month=?
                AND (state='AVAILABLE' OR (state='RESERVED' AND override_date=?))""",
                change, user, month, date)
            if (reserved == 1) continue
            val changed = db.update("""INSERT INTO cheat_month_slots
                (user_id,calendar_month,state,version,pending_change_id) VALUES (?,?,'PENDING_CHANGE',1,?)
                ON CONFLICT (user_id,calendar_month) DO NOTHING""", user, month, change)
            if (changed != 1) throw UserFailure("CHEAT_DAY_LIMIT_REACHED", 409)
        }
        val id = old?.id ?: store.newId()
        val touched = listOfNotNull(date, target).distinct()
        val deadline = open.deadline(touched.min())
        val first = db.queryForObject("SELECT latest_seq+1 FROM progress_source_accounts WHERE user_id=?",
            Long::class.java, user)!!
        var revision = 0L
        for (day in touched) {
            revision = store.bump(user)
            store.event(user, "user.goal_override.changed", revision, mapOf(
                "userId" to user, "localDate" to day, "changeId" to change, "validBefore" to deadline.toString(),
                "previousOverride" to "CHEAT_DAY".takeIf { old?.localDate == day },
                "override" to "CHEAT_DAY".takeIf { day == target },
            ), 3)
        }
        db.update("""INSERT INTO override_changes(user_id,change_id,operation,command_key,old_date,new_date,
            override_id,revision,first_seq,last_seq,valid_before) VALUES (?,?,?,?,?,?,?,?,?,?,?)""",
            user, change, operation, key, old?.localDate, target, id, revision, first, first + touched.size - 1,
            deadline.atOffset(ZoneOffset.UTC))
        return DailyOverride(id, target ?: date, OverrideCommand(OverrideType.CHEAT_DAY, unlimitedCalories = true), revision)
    }
}
