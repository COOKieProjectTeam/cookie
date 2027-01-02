package com.cookie.nutrition

import com.cookie.user.client.UserPlanningClient
import com.cookie.user.client.UserPlanningFailure
import com.cookie.user.client.generated.model.DiaryCalendar
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component
import org.springframework.jdbc.core.JdbcTemplate
import tools.jackson.databind.JsonNode
import java.net.URI
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

interface DiaryCalendarSource {
    fun now(): Instant = Instant.now()
    fun read(user: UUID, token: String, trace: String?): DiaryCalendar
}

@Component
class UserDiaryCalendar(settings: DiarySettings, env: Environment, private val providers: DiaryProviders) : DiaryCalendarSource {
    private val path = settings.userTokenPath
    private val client = settings.userOrigin.takeIf(String::isNotBlank)?.let {
        require(path.isNotBlank())
        UserPlanningClient(URI.create(it),env.activeProfiles.isNotEmpty() && env.activeProfiles.all { p -> p in setOf("dev","test") })
    }

    override fun read(user: UUID, token: String, trace: String?): DiaryCalendar = try {
        require(token.isNotBlank())
        checkNotNull(client).call(providers.workload(path)) { it.getDiaryCalendar(token,trace) }
    } catch (e: Exception) {
        if (e is InterruptedException) Thread.currentThread().interrupt()
        if (e is UserPlanningFailure && (e.status == 403 || e.status == 404 && e.code == "ACCOUNT_DELETED"))
            throw NutritionFailure(403,"ACCESS_DENIED")
        throw NutritionFailure(503,"DIARY_CALENDAR_UNAVAILABLE")
    }
}

internal class NeedCalendar : RuntimeException(null,null,false,false)

/** Request-local only. Resolve outside JDBC after checking for a committed replay.
 * On the committing pass check the same boundaries again after the account lock. */
internal class FoodAccess(private val source: DiaryCalendarSource?, private val user: UUID,
                          private val token: String, private val trace: String?, private val validUntil: Instant) {
    private var loaded: Result<DiaryCalendar>? = null
    private var checked = false

    val awaitingOpening get() = loaded?.getOrNull()?.awaitingOpening == true

    fun load() {
        loaded = try {
            val value = checkNotNull(source).read(user,token,trace)
            val days = value.days
            require(value.accountId == user && days.size in 1..2)
            require(days.all { it.openedAt.toInstant().atZone(ZoneId.of(it.timezone)).toLocalDate() == it.localDate })
            require(days.zipWithNext().all { (a,b) -> a.localDate < b.localDate && a.openedAt.isBefore(b.openedAt) })
            require(!days.last().openedAt.isAfter(value.observedAt) && value.refreshAt.isAfter(value.observedAt))
            Result.success(value)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun unavailable(): Nothing = throw NutritionFailure(503,"DIARY_CALENDAR_UNAVAILABLE")
    private fun window(): DiaryCalendar {
        val calendar = (loaded ?: throw NeedCalendar()).getOrElse {
            if (it is NutritionFailure) throw it
            unavailable()
        }
        if (source!!.now() >= calendar.refreshAt.toInstant()) throw NutritionFailure(409,"DIARY_WINDOW_CHANGED")
        return calendar
    }

    fun describe(s: Snapshots, date: LocalDate): JsonNode? {
        val calendar = try { window() } catch (e: NutritionFailure) {
            if (e.status == 403) throw e
            return null
        }
        return s.obj("editable" to calendar.days.any { it.localDate == date },
            "days" to calendar.days, "awaitingOpening" to calendar.awaitingOpening,
            "serverNow" to source!!.now(), "refreshAt" to calendar.refreshAt)
    }

    fun checkDate(date: LocalDate) {
        if (window().days.none { it.localDate == date }) throw NutritionFailure(409,"DIARY_DAY_CLOSED")
        checked = true
    }

    fun checkTime(s: Snapshots, value: JsonNode) {
        val at = s.timestamp(value,"eatenAt").toInstant()
        val date = s.date(value)
        val calendar = window()
        if (at > source!!.now()) throw NutritionFailure(400,"FOOD_IN_FUTURE")
        checkDate(date)
        val actual = calendar.days.lastOrNull { at >= it.openedAt.toInstant() }
        if (actual?.localDate != date) throw NutritionFailure(400,"DIARY_DATE_MISMATCH")
    }

    /** Same owner lock as ProgressSourceJournal.requestCut. A newer marker
     * can prove an accelerated opening even before its WAL acknowledgement.
     * Abort the whole local transaction, including receipts and outbox. */
    fun finish(jdbc: JdbcTemplate) {
        if (!checked) return
        val observed = window().observedAt.toInstant()
        val boundary = jdbc.query(
            "SELECT admission_boundary FROM progress_source_accounts WHERE user_id=?",
            { row, _ -> row.getObject(1, java.time.OffsetDateTime::class.java)?.toInstant() }, user,
        ).singleOrNull()
        if (boundary != null && boundary >= observed) throw NutritionFailure(409,"DIARY_WINDOW_CHANGED")
        if (Instant.now() >= validUntil) throw NutritionFailure(401,"UNAUTHORIZED")
        window()
    }
}
