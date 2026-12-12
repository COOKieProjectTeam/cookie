package com.cookie.media

import com.cookie.media.generated.runtime.api.SystemApi
import com.cookie.media.generated.runtime.model.ProbeStatus
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Controller

@Controller
internal class RuntimeController(
    private val jdbc: JdbcTemplate,
    private val auth: MediaAuth,
    private val messaging: MediaMessaging,
) : SystemApi {
    override fun getLiveness(): ResponseEntity<ProbeStatus> = ResponseEntity.ok(ProbeStatus(ProbeStatus.Status.ok))

    override fun getReadiness(): ResponseEntity<ProbeStatus> {
        val ready = auth.ready() && messaging.ready() && runCatching {
            // Validate runtime access to the upgraded schema even on an empty installation.
            jdbc.queryForObject("""
                SELECT singleton FROM ready_scan WHERE singleton
                  AND has_table_privilege('media_objects','SELECT')
                  AND has_column_privilege('inbox_events','event_type','INSERT')
                  AND has_column_privilege('ready_scan','continuation_token','UPDATE')
            """, Boolean::class.java) == true
        }.getOrDefault(false)
        return if (ready) getLiveness() else ResponseEntity.status(503).body(ProbeStatus(ProbeStatus.Status.not_ready))
    }
}
