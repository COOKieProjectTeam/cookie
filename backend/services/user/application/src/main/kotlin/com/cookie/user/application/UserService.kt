package com.cookie.user.application

import com.cookie.user.domain.*
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

/** Persistence owns the local transaction; callers can never supply a second owner. */
interface UserStore {
    fun profile(userId: UUID): Profile
    fun update(userId: UUID, key: UUID, value: ProfileChange): Profile
    fun hydration(userId: UUID): HydrationGoal
    fun setHydration(userId: UUID, key: UUID, targetMl: Int): HydrationGoal
    fun cheatDays(userId: UUID, month: YearMonth, until: Instant): CheatDayCalendar
    fun createCheatDay(userId: UUID, key: UUID, date: LocalDate, until: Instant): CheatDayRecord
    fun moveCheatDay(userId: UUID, key: UUID, id: UUID, target: LocalDate, expected: Long, until: Instant): CheatDayRecord
    fun deleteCheatDay(userId: UUID, key: UUID, id: UUID, expected: Long, until: Instant)
}

class UserService(private val store: UserStore) {
    fun profile(userId: UUID) = store.profile(userId)
    fun update(userId: UUID, key: UUID, value: ProfileChange): Profile { value.validate(); return store.update(userId, key, value) }
    fun hydration(userId: UUID) = store.hydration(userId)
    fun setHydration(userId: UUID, key: UUID, targetMl: Int): HydrationGoal {
        ensure(targetMl in 1..20000); return store.setHydration(userId, key, targetMl)
    }

    fun cheatDays(userId: UUID, month: YearMonth, until: Instant): CheatDayCalendar {
        ensure(month.year in 1..9999)
        return store.cheatDays(userId, month, until)
    }

    fun createCheatDay(userId: UUID, key: UUID, date: LocalDate, until: Instant): CheatDayRecord {
        ensure(date.year in 1..9999)
        return store.createCheatDay(userId, key, date, until)
    }

    fun moveCheatDay(userId: UUID, key: UUID, id: UUID, target: LocalDate, expected: Long, until: Instant): CheatDayRecord {
        ensure(expected > 0 && target.year in 1..9999)
        return store.moveCheatDay(userId, key, id, target, expected, until)
    }

    fun deleteCheatDay(userId: UUID, key: UUID, id: UUID, expected: Long, until: Instant) {
        ensure(expected > 0)
        store.deleteCheatDay(userId, key, id, expected, until)
    }
}
