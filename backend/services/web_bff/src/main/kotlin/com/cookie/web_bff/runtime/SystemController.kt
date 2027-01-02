package com.cookie.web_bff.runtime

import com.cookie.web_bff.generated.runtime.api.SystemApi
import com.cookie.web_bff.generated.runtime.model.ProbeStatus
import com.cookie.web_bff.session.StoreBinding
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.web.bind.annotation.RestController

@RestController
class SystemController(private val jdbc: JdbcTemplate, private val binding: StoreBinding) : SystemApi {
    init {
        binding.requireReady(jdbc)
    }

    override fun getLiveness() = ResponseEntity.ok(ProbeStatus(ProbeStatus.Status.ok))

    override fun getReadiness(): ResponseEntity<ProbeStatus> =
        if (binding.ready(jdbc)) getLiveness()
        else ResponseEntity.status(503).body(ProbeStatus(ProbeStatus.Status.not_ready))
}
