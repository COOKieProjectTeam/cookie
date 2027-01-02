package com.cookie.user

import com.cookie.contracts.calendar.*
import com.cookie.user.persistence.planningDates
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.LocalDate
import java.time.ZoneOffset

class PlanningDatesTest {
    private val today = LocalDate.parse("2026-12-16")
    private val midnight = today.atStartOfDay().toInstant(ZoneOffset.UTC)
    private val day = OpenDay(today, ZoneOffset.UTC, midnight.plusSeconds(86400))
    private val mapper = JsonMapper.builder().findAndAddModules().build()

    @Test fun onlyTheOpenDayKeepsItsEarlierGoalAfterRecalculation() {
        val start = today.minusDays(2)
        val zones = listOf(ZoneRevision(day.zone, 1, midnight.minusSeconds(172800)))
        val goals = listOf(
            CertifiedGoal("previous", 1, start, true, zones.first().at, start),
            CertifiedGoal("new", 2, today, true, midnight.plusSeconds(3600), today),
        )
        val week = GoalPolicy.week(zones, goals, start)
        val result = mapper.valueToTree<JsonNode>(planningDates(start, day, week, mapOf(today.plusDays(1) to 5L)))
        val dates = result.path("days").toList()
        assertThat(result.has("goal")).isFalse()
        assertThat(dates).hasSize(7)
        assertThat(week[today]?.goal).isEqualTo("previous")
        assertThat(dates.none { it.has("targets") }).isTrue()
        assertThat(dates[2].path("calendarState").asString()).isEqualTo("OPEN")
        assertThat(dates[3].path("cheatDay").asBoolean()).isTrue()
        assertThat(dates[3].path("overrideRevision").longValue()).isEqualTo(5L)
    }

    @Test fun returningAcrossTheDateLineKeepsTomorrowsEarlierGoal() {
        val west = ZoneOffset.ofHours(-12)
        val east = ZoneOffset.ofHours(14)
        val opened = today.atStartOfDay().toInstant(west)
        val localDay = OpenDay(today, west, opened.plusSeconds(86400))
        val accepted = opened.plusSeconds(22 * 3600 + 1800)
        val effective = accepted.atZone(east).toLocalDate()
        val zones = listOf(
            ZoneRevision(west, 1, opened),
            ZoneRevision(east, 2, accepted.minusSeconds(60)),
            ZoneRevision(west, 3, accepted.plusSeconds(60)),
        )
        val goals = listOf(
            CertifiedGoal("previous", 1, today, true, opened, today),
            CertifiedGoal("new", 2, effective, true, accepted, effective),
        )
        val start = today.plusDays(1)
        val week = GoalPolicy.week(zones, goals, start)
        val result = mapper.valueToTree<JsonNode>(planningDates(start, localDay, week, emptyMap()))
        assertThat(result.has("goal")).isFalse()
        val dates = result.path("days").toList()
        assertThat(week[start]?.goal).isEqualTo("previous")
        assertThat(dates.none { it.has("targets") }).isTrue()
        assertThat(dates.first().path("calendarState").asString()).isEqualTo("FUTURE")
    }

    @Test fun missingGoalIsNeverFilledFromAnotherDate() {
        val dates = (0L..6L).associate { today.plusDays(it) to ProjectedDate(if (it == 0L) null else "future", false) }
        val result = mapper.valueToTree<JsonNode>(planningDates(today, day, dates, emptyMap()))
        assertThat(result.has("goal")).isFalse()
        assertThat(result.path("days")[0].has("targets")).isFalse()
        assertThat(result.path("days")[1].has("targets")).isFalse()
    }

    @Test fun travelAndClosedWindowsDoNotExposeGoals() {
        val dates = (0L..6L).associate { today.plusDays(it) to ProjectedDate("shared", it == 6L) }
        val result = mapper.valueToTree<JsonNode>(planningDates(today, day, dates, mapOf(today.plusDays(6) to 8L)))
        assertThat(result.path("days")[6].path("cheatDay").asBoolean()).isFalse()
        assertThat(result.path("days")[6].path("overrideRevision").asLong()).isZero()
        assertThat(result.has("goal")).isFalse()
        assertThat(result.path("days")[6].path("calendarState").asString()).isEqualTo("TRAVEL_SKIPPED")
        assertThat(result.path("days").none { it.has("targets") }).isTrue()
        val closed = day.copy(date = today.plusDays(7))
        val history = mapper.valueToTree<JsonNode>(planningDates(today, closed, dates, emptyMap()))
        assertThat(history.has("goal")).isFalse()
        assertThat(history.path("days").none { it.has("targets") }).isTrue()
    }
}
