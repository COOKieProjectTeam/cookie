package com.cookie.nutrition

import com.cookie.user.client.generated.model.DiaryCalendar
import com.cookie.user.client.generated.model.DiaryOpening
import java.time.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class TestDiaryCalendar : DiaryCalendarSource {
    @Volatile var current = Instant.EPOCH
    @Volatile var failed = false
    @Volatile var afterRead: (() -> Unit)? = null
    val calls = AtomicInteger()
    private lateinit var days: List<DiaryOpening>
    private lateinit var refresh: Instant
    private var waiting = false

    fun reset() {
        afterRead = null
        failed = false
        calls.set(0)
        set("2026-10-21T20:00:00Z")
    }
    fun set(at: String, zone: String = "America/New_York") {
        val today = Instant.parse(at).atZone(ZoneId.of(zone)).toLocalDate()
        val dates = listOf(today.minusDays(1),today).filter { it.year > 0 }
        open(at,today.plusDays(1).atStartOfDay(ZoneId.of(zone)).toInstant().toString(),
            dates.map { day -> DiaryOpening(day,day.atStartOfDay(ZoneId.of(zone)).toOffsetDateTime(),zone) })
    }
    fun open(at: String, until: String, openings: List<DiaryOpening>, pending: Boolean = false) {
        days = openings
        current = Instant.parse(at)
        refresh = Instant.parse(until)
        waiting = pending
    }
    override fun now() = current
    override fun read(user: UUID, token: String, trace: String?): DiaryCalendar {
        calls.incrementAndGet()
        check(!failed)
        return DiaryCalendar(user,current.atOffset(ZoneOffset.UTC),refresh.atOffset(ZoneOffset.UTC),waiting,days).also { afterRead?.invoke() }
    }
}
