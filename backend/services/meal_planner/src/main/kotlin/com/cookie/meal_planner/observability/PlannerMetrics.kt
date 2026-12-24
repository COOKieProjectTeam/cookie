package com.cookie.meal_planner.observability

import com.cookie.meal_planner.persistence.MealPlannerDatabase
import io.micrometer.core.instrument.Gauge
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.util.concurrent.atomic.AtomicLong

/** Sample outside the scrape path. A failed sample is unknown, never a zero backlog. */
@Component
class PlannerMetrics(private val db:MealPlannerDatabase) {
    private val values=listOf("jobs.pending","jobs.running","jobs.oldest.age.seconds","reservations.pending",
        "reservations.oldest.age.seconds","outbox.pending","outbox.oldest.age.seconds","delivery.blocked").map { label ->
        AtomicLong(-1).also { ref ->
            Gauge.builder("cookie.meal_planner.$label",ref) { it.get().toDouble() }.register(db.metrics)
        }
    }

    @Scheduled(fixedDelay=15000)
    fun sample() {
        try {
            val result=db.jdbc.query("""WITH waiting AS (
                    SELECT created_at FROM cook_start_reservations WHERE state='RESERVED'
                    UNION ALL SELECT created_at FROM diary_reservations WHERE state='RESERVED'
                ), jobs AS (
                    SELECT count(*) FILTER(WHERE state='PENDING'),count(*) FILTER(WHERE state='RUNNING'),
                        coalesce(extract(epoch FROM now()-min(created_at)),0)
                    FROM generation_jobs WHERE state IN ('PENDING','RUNNING')
                ), reservations AS (
                    SELECT count(*),coalesce(extract(epoch FROM now()-min(created_at)),0) FROM waiting
                ), delivery AS (
                    SELECT count(*),coalesce(extract(epoch FROM now()-min(created_at)),0)
                    FROM outbox_events WHERE published_at IS NULL
                )
                SELECT jobs.*,reservations.*,delivery.*,
                    (blocked OR checked_at IS NULL OR checked_at<now()-interval '5 minutes')::integer
                FROM jobs,reservations,delivery,meal_planner_delivery_guard WHERE singleton""",
                { row,_ -> values.indices.map { row.getLong(it+1) } }).single()
            values.forEachIndexed { index,ref -> ref.set(result[index]) }
        } catch (_: org.springframework.dao.DataAccessException) {
            values.forEach { it.set(-1) }
            db.metrics.counter("cookie.meal_planner.observation.failures").increment()
        }
    }
}
