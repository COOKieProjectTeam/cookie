package com.cookie.media

import com.cookie.platform.web.RequestIdFilter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.TestComponent
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.ObjectMapper
import java.util.UUID

class MediaErrorHandlerTest {
    @TestComponent
    @RestController
    class TestFailures {
        @GetMapping("/unexpected")
        fun unexpected(): String = throw IllegalStateException("private diagnostic")

        @GetMapping("/unavailable")
        fun unavailable(): String = throw DataAccessResourceFailureException("private database connection")
    }

    private val mvc = MockMvcBuilders.standaloneSetup(TestFailures())
        .setControllerAdvice(MediaErrorHandler())
        .addFilters<StandaloneMockMvcBuilder>(RequestIdFilter(), MediaFilter())
        .build()

    @Test fun serverFailuresOnlyReturnThePublicCodeAndCorrelationId() {
        val mapper = ObjectMapper()
        for ((path, status, code) in listOf(
            Triple("/unexpected", 500, "INTERNAL_ERROR"),
            Triple("/unavailable", 503, "TEMPORARILY_UNAVAILABLE"),
        )) {
            val requestId = UUID.randomUUID().toString()
            val response = mvc.perform(get(path).header("X-Request-Id", requestId)).andReturn().response
            assertEquals(status, response.status)
            assertEquals(requestId, response.getHeader("X-Request-Id"))
            val json = mapper.readTree(response.contentAsByteArray)
            assertEquals(setOf("code", "requestId"), json.properties().map { it.key }.toSet())
            assertEquals(code, json.path("code").stringValue())
            assertEquals(requestId, json.path("requestId").stringValue())
        }
    }
}
