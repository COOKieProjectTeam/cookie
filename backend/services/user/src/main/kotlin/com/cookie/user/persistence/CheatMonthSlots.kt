package com.cookie.user.persistence

import com.cookie.contracts.calendar.CalendarPolicy
import com.cookie.contracts.calendar.OpenDay
import com.cookie.contracts.calendar.ZoneRevision
import com.cookie.contracts.calendar.SkippedDate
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
    private val calendar: ((UUID) -> OpenDay)? = null,
) {
    private val db get() = store.jdbc

    private val record = org.springframework.jdbc.core.RowMapper { row, _ ->
        CheatDayRecord(
            row.getObject("id", UUID::class.java), row.getObject("local_date", LocalDate::class.java), row.getLong("revision"),
        )
    }

    private fun monthlyLimit() = db.queryForObject("SELECT user_cheat_day_limit()", Int::class.java)!!

    /** Hold the exclusive account lock throughout settlement and selection of a reusable slot. */
    private fun settle(user: UUID): OpenDay? {
        val history = try {
            store.verifiedZones(user)
        } catch (failure: UserFailure) {
            if (failure.code == "CALENDAR_PENDING") return null
            throw failure
        }
        val gaps = mutableListOf<SkippedDate>()
        val day = CalendarPolicy.current(history, store.calendarNow(), gaps::add) ?: return null
        for (gap in gaps) {
            val booked = db.queryForObject("""SELECT EXISTS(SELECT FROM cheat_month_slots
                WHERE user_id=? AND override_date=? AND state IN ('RESERVED','SPENT'))""",
                Boolean::class.java, user, gap.date)
            if (booked == true && db.queryForObject("SELECT user_release_skipped_day(?,?,?,?,?)",
                    Boolean::class.java, user, gap.date, gap.previousSeq, gap.nextSeq,
                    gap.nextOpenedAt.atOffset(ZoneOffset.UTC)) != true) throw UserFailure("CALENDAR_PENDING", 503)
        }
        db.update("""UPDATE cheat_month_slots SET state='SPENT',consumed_at=clock_timestamp(),version=version+1
            WHERE user_id=? AND state='RESERVED' AND override_date<?""", user, day.date)
        return day
    }

    fun list(user: UUID, month: YearMonth): CheatDayCalendar {
        if (db.queryForObject("""SELECT EXISTS(SELECT FROM cheat_month_slots WHERE user_id=? AND
            calendar_month=? AND state='PENDING_CHANGE')""", Boolean::class.java, user, month.atDay(1)) == true
        ) throw UserFailure("OVERRIDE_PENDING", 503)
        settle(user)
        val days = db.query("""SELECT id,local_date,revision FROM daily_goal_overrides
            WHERE user_id=? AND cheat_month=? ORDER BY local_date""", record, user, month.atDay(1))
        return CheatDayCalendar(monthlyLimit(), days)
    }

    /** Never hold the account lock or a JDBC connection while waiting for logical decoding. */
    fun <T : Any> confirm(user: UUID, key: UUID, operation: String, until: Instant, submit: () -> T): T {
        ensure(key.version() == 4 && key.variant() == 2)
        check(!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
        store.read(user, until) { Unit } // Bootstrap separately so capture can prove the first timezone.
        // Settle already closed slots before the command transaction. Its rejection must
        // not roll back consumption. A missing proof never frees an occupied slot.
        store.transactions.executeWithoutResult {
            store.lock(user)
            store.checkAccess(until)
            if (store.deleted(user)) throw UserFailure("ACCOUNT_DELETED", 403)
            settle(user)
        }
        val deadline = System.nanoTime() + 2_000_000_000L
        var result: T? = null
        while (true) {
            try {
                if (result == null) result = submit()
                val decision = store.read(user, until) {
                    db.query("""SELECT decision FROM override_changes WHERE user_id=? AND operation=? AND command_key=?""",
                        { row, _ -> row.getString(1) }, user, operation, key).singleOrNull() ?: throw UserFailure("OVERRIDE_PENDING", 503)
                }
                when (decision) {
                    "APPLIED" -> return result
                    "REJECTED" -> throw UserFailure("DAY_CLOSED", 409)
                    else -> throw UserFailure("OVERRIDE_PENDING", 503)
                }
            } catch (failure: UserFailure) {
                if (failure.status != 503 || System.nanoTime() >= deadline) throw failure
            }
            Thread.sleep(25)
        }
    }

    /** A move within a month reuses the source slot even when all other slots are occupied. */
    fun reserve(
        user: UUID, key: UUID, operation: String, sourceId: UUID?, target: LocalDate?, expected: Long?,
    ): CheatDayRecord {
        // The WAL cursor or midnight may have advanced since the pre-command settlement.
        val open = calendar?.invoke(user) ?: settle(user) ?: throw UserFailure("CALENDAR_PENDING", 503)
        val old = sourceId?.let {
            db.query("SELECT id,local_date,revision FROM daily_goal_overrides WHERE user_id=? AND id=?",
                record, user, it).singleOrNull() ?: throw UserFailure("CHEAT_DAY_NOT_FOUND", 404)
        }
        if (expected != old?.revision) throw UserFailure("VERSION_CONFLICT", 409)
        ensure(old?.localDate != target)
        val touched = listOfNotNull(old?.localDate, target)
        if (touched.min() < open.date) throw UserFailure("DAY_CLOSED", 409)
        if (target != null && db.queryForObject(
                "SELECT EXISTS(SELECT FROM daily_goal_overrides WHERE user_id=? AND local_date=?)",
                Boolean::class.java, user, target) == true
        ) throw UserFailure("CHEAT_DAY_ALREADY_EXISTS", 409)

        val change = store.newId()
        if (old != null) {
            val changed = db.update("""UPDATE cheat_month_slots
                SET state='PENDING_CHANGE',version=version+1,pending_change_id=?
                WHERE user_id=? AND override_date=? AND state='RESERVED'""", change, user, old.localDate)
            if (changed != 1) throw UserFailure("DAY_CLOSED", 409)
        }
        if (target != null && old?.localDate?.withDayOfMonth(1) != target.withDayOfMonth(1)) {
            reserveFreeSlot(user, target.withDayOfMonth(1), change)
        }
        val id = old?.id ?: store.newId()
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
        return CheatDayRecord(id, target ?: requireNotNull(old).localDate, revision)
    }

    private fun reserveFreeSlot(user: UUID, month: LocalDate, change: UUID) {
        // The account lock covers selection and mutation. RLS excludes spent and pending slots from updates.
        val used = db.queryForList("""SELECT slot_no FROM cheat_month_slots
            WHERE user_id=? AND calendar_month=? AND state<>'AVAILABLE'""", Int::class.java, user, month)
        val slot = (1..monthlyLimit()).firstOrNull { it !in used }
            ?: throw UserFailure("CHEAT_DAY_LIMIT_REACHED", 409)
        val changed = db.update("""UPDATE cheat_month_slots
            SET state='PENDING_CHANGE',version=version+1,pending_change_id=?
            WHERE user_id=? AND calendar_month=? AND slot_no=? AND state='AVAILABLE'""", change, user, month, slot)
        if (changed == 0) db.update("""INSERT INTO cheat_month_slots
            (user_id,calendar_month,slot_no,state,version,pending_change_id)
            VALUES (?,?,?,'PENDING_CHANGE',1,?)""", user, month, slot, change)
    }
}
