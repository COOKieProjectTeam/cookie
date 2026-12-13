package com.cookie.mobile

import com.cookie.mobile.generated.api.RecipesApi
import com.sun.net.httpserver.HttpServer
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RecipeCallTest {
    @Test fun generatedClientDistinguishesConflictsAndIgnoresUnusableDetails() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val calls = AtomicInteger()
        val id = UUID.randomUUID().toString()
        val session = UUID.randomUUID().toString()
        val active = """{"code":"ACTIVE_SESSION_EXISTS","requestId":"$id","details":{"sessionId":"$session","actions":"RESUME,CANCEL"}}"""
        val responses = listOf(
            409 to active,
            409 to """{"code":"RECIPE_VERSION_CONFLICT","requestId":"$id","details":{"currentVersion":"2"}}""",
            400 to active,
            409 to """{"code":"ACTIVE_SESSION_EXISTS","requestId":"$id"}""",
            409 to """{"code":"UNKNOWN","requestId":"$id"}""",
            401 to """{"code":"UNKNOWN","requestId":"$id"}""",
            409 to active.replace(id, UUID.randomUUID().toString()),
            502 to "<html>private upstream</html>",
        )
        server.createContext("/v1/recipes") { exchange ->
            val (status, body) = responses.getOrNull(calls.getAndIncrement()) ?: (500 to "")
            exchange.responseHeaders.set("Content-Type", "application/json")
            exchange.responseHeaders.set("X-Request-Id", id)
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val engine = CIO.create()
        try {
            val api = RecipesApi(baseUrl = "http://127.0.0.1:${server.address.port}/v1", httpClientEngine = engine)
            api.setBearerToken("test-token")
            suspend fun denied() = assertFailsWith<RecipeRequestException> { recipeCall { api.getRecipe(id) } }
            val busy = denied()
            assertEquals(id, busy.requestId)
            assertEquals(session, busy.sessionId)
            assertEquals(setOf(CookingAction.RESUME, CookingAction.CANCEL), busy.actions)
            val changed = denied()
            assertEquals(2L, changed.currentVersion)
            assertNotEquals(busy.userMessage(), changed.userMessage())
            repeat(6) {
                val other = denied()
                assertNull(other.sessionId)
                assertTrue(other.actions.isEmpty())
                assertEquals("Не удалось выполнить запрос.", other.userMessage())
                assertFalse(other.toString().contains("private"))
                assertNull(other.cause)
            }
            assertEquals(responses.size, calls.get())
        } finally {
            engine.close()
            server.stop(0)
        }
    }

    @Test fun cancellationPropagates() = runBlocking {
        val cancelled = CancellationException("cancelled")
        assertSame(cancelled, assertFailsWith<CancellationException> { recipeCall<Unit> { throw cancelled } })
    }
}
