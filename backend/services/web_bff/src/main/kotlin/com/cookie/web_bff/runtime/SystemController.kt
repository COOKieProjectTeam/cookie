package com.cookie.web_bff.runtime

import com.cookie.web_bff.generated.runtime.api.SystemApi
import com.cookie.web_bff.generated.runtime.model.ProbeStatus
import org.springframework.dao.DataAccessException
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.web.bind.annotation.RestController

@RestController
class SystemController(private val jdbc: JdbcTemplate) : SystemApi {
    init {
        check(sessionStoreReady()) { "Web BFF requires a migrated database and a restricted web_bff_app role" }
    }

    override fun getLiveness() = ResponseEntity.ok(ProbeStatus(ProbeStatus.Status.ok))

    override fun getReadiness(): ResponseEntity<ProbeStatus> =
        if (sessionStoreReady()) getLiveness()
        else ResponseEntity.status(503).body(ProbeStatus(ProbeStatus.Status.not_ready))

    private fun sessionStoreReady() = try {
        jdbc.queryForObject(
            """
            SELECT current_user = 'web_bff_app'
               AND NOT has_database_privilege(current_database(), 'CREATE')
               AND NOT has_schema_privilege('public', 'CREATE')
               AND NOT has_schema_privilege('web_bff', 'CREATE')
               AND has_schema_privilege('web_bff', 'USAGE')
               AND has_table_privilege('web_bff.sessions', 'SELECT')
               AND has_table_privilege('web_bff.sessions', 'INSERT')
               AND has_table_privilege('web_bff.sessions', 'UPDATE')
               AND has_table_privilege('web_bff.sessions', 'DELETE')
               AND NOT has_table_privilege('web_bff.sessions', 'TRUNCATE, REFERENCES, TRIGGER')
            """.trimIndent(),
            Boolean::class.java,
        ) == true
    } catch (_: DataAccessException) {
        false
    }
}
