package com.cookie.catalogtests

import com.cookie.food_catalog.api.Failures
import com.cookie.platform.web.RequestIdFilter
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.annotation.*

class FailureStatusTest {
    @RestController
    class Endpoint {
        @GetMapping("/broken") fun broken(): String = error("private-marker")
        @GetMapping("/db") fun db(): String = throw org.springframework.dao.DataAccessResourceFailureException("private-marker")
    }
    private val mvc = MockMvcBuilders.standaloneSetup(Endpoint()).setControllerAdvice(Failures())
        .addFilter<org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder>(RequestIdFilter(), "/*").build()

    @Test fun unexpectedErrorsAreInternal() {
        val response = mvc.perform(get("/broken")).andReturn().response
        assertThat(response.status).isEqualTo(500)
        assertThat(response.contentAsString).contains("INTERNAL_ERROR").doesNotContain("private-marker")
    }
    @Test fun dependencyFailuresRemainUnavailable() {
        val response = mvc.perform(get("/db")).andReturn().response
        assertThat(response.status).isEqualTo(503)
        assertThat(response.contentAsString).contains("SOURCE_UNAVAILABLE").doesNotContain("private-marker")
    }
    @Test fun unsupportedMethodKeepsAllow() {
        val response = mvc.perform(post("/db")).andReturn().response
        assertThat(response.status).isEqualTo(405)
        assertThat(response.getHeader("Allow")).contains("GET")
    }
}
