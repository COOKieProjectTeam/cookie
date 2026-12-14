package com.cookie.recipe

import com.cookie.platform.web.RequestIdFilter
import com.cookie.recipe.config.RecipeConfiguration
import com.cookie.recipe.config.RecipeProperties
import com.cookie.recipe.transport.Errors
import com.cookie.recipe.transport.RecipesController
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mockito
import org.springframework.boot.test.context.TestComponent
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.ObjectMapper
import java.util.UUID

class RecipeErrorsTest {
    @TestComponent
    @RestController
    class Faults {
        @GetMapping("/unexpected")
        fun unexpected(): String = throw IllegalStateException("private diagnostic")

        @GetMapping("/database")
        fun database(): String = throw DataAccessResourceFailureException("private connection")
    }

    private inline fun <reified T : Any> mock(): T = Mockito.mock(T::class.java)
    private val mapper = ObjectMapper()
    private val mvc = MockMvcBuilders.standaloneSetup(
        RecipesController(mock(), mock(), mock(), mock(), mock(), mock(), MockHttpServletRequest(), mock()), Faults()
    ).setControllerAdvice(Errors())
        .addFilters<StandaloneMockMvcBuilder>(RequestIdFilter(),
            RecipeConfiguration(MockEnvironment()).bodyLimit(RecipeProperties(), mapper))
        .build()

    private fun expect(request: MockHttpServletRequestBuilder, status: Int, code: String) {
        val id = UUID.randomUUID().toString()
        val response = mvc.perform(request.header("X-Request-Id",id)).andReturn().response
        assertEquals(status,response.status)
        assertEquals(id,response.getHeader("X-Request-Id"))
        val error = mapper.readTree(response.contentAsByteArray)
        assertEquals(code,error.text("code"))
        assertEquals(id,error.text("requestId"))
        assertEquals(setOf("code","requestId"),error.properties().map { it.key }.toSet())
    }

    @ParameterizedTest
    @ValueSource(strings=["/v1/recipes/not-a-uuid","/v1/recipes?limit=invalid"])
    fun malformedPathOrQuery(path: String) = expect(get(path),400,"INVALID_REQUEST")

    @Test fun malformedIdempotencyHeader() {
        val id = UUID.randomUUID()
        expect(post("/v1/recipes/$id/cooking-sessions").header("Idempotency-Key","invalid")
            .contentType("application/json").content("""{"servings":1,"selection":{"recipeId":"$id",
            "recipeVersion":1,"variantId":"$id","excludedLineIds":[],"choiceSelections":[],"quantitySteps":[]}}"""),
            400,"INVALID_REQUEST")
    }

    @Test fun methodNotAllowedKeepsAllow() {
        val response = mvc.perform(post("/v1/recipes")).andReturn().response
        assertEquals(405,response.status)
        check(response.getHeader("Allow").orEmpty().split(",").any { it.trim()=="GET" })
    }

    @Test fun publicChallenge() {
        val response = mvc.perform(get("/v1/recipes")).andReturn().response
        assertEquals(401,response.status)
        assertEquals("Bearer",response.getHeader("WWW-Authenticate"))
    }

    @Test fun rejectionBeforeMvc() =
        expect(post("/v1/recipes").content(ByteArray(262145)),413,"PAYLOAD_TOO_LARGE")

    @Test fun unexpectedFailure() = expect(get("/unexpected"),500,"INTERNAL_ERROR")
    @Test fun databaseFailure() = expect(get("/database"),503,"UNAVAILABLE")
}
