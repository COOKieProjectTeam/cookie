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
            jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM media_objects)", Boolean::class.java) != null
        }.getOrDefault(false)
        return if (ready) getLiveness() else ResponseEntity.status(503).body(ProbeStatus(ProbeStatus.Status.not_ready))
    }
}
