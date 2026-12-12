package com.cookie.nutrition

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowCallbackHandler
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.util.UUID

private data class RecentKey(val name: String, val source: JsonNode)
private data class Recent(val key: RecentKey, val at: Instant, val order: Long, val food: JsonNode)

/** Keep only the best distinct results. PostgreSQL timestamps would round nanoseconds.
 * SQL UUID order and then array order break ties at the same instant, as in the diary.
 */
internal fun recentFoods(jdbc: JdbcTemplate, snapshots: Snapshots, user: UUID, limit: Int): JsonNode {
    val latest = mutableMapOf<RecentKey, Recent>()
    val ranked = sortedSetOf(compareByDescending<Recent> { it.at }.thenBy { it.order })
    var order = 0L
    jdbc.query({ connection ->
        connection.prepareStatement(
            "SELECT document::text FROM meals WHERE user_id=? AND document IS NOT NULL ORDER BY id"
        ).apply {
            setObject(1, user)
            fetchSize = 16
        }
    }, RowCallbackHandler { row ->
        val meal = snapshots.mapper.readTree(row.getString(1))
        val at = snapshots.timestamp(meal, "eatenAt").toInstant()
        if (ranked.size == limit && at <= ranked.last().at) return@RowCallbackHandler
        for (dish in meal.path("dishes")) for (item in dish.path("items")) {
            val source = item.path("source") as tools.jackson.databind.node.ObjectNode
            for (field in listOf("id", "recognitionId")) {
                if (source.hasNonNull(field)) source.put(field, snapshots.uuid(source, field).toString())
            }
            val key = RecentKey(item.path("name").stringValue(), source)
            val previous = latest[key]
            if (previous != null && previous.at >= at) continue
            if (previous != null) ranked.remove(previous)
            val recent = Recent(key, at, order++, snapshots.obj("name" to key.name, "lastUsedAt" to meal.path("eatenAt"),
                "previousAmount" to item.path("amount"), "source" to source))
            latest[key] = recent
            ranked.add(recent)
            if (ranked.size > limit) latest.remove(ranked.pollLast()!!.key)
        }
    })
    return snapshots.obj("items" to ranked.map { it.food })
}
