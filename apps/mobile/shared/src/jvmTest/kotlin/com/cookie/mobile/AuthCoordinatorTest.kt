package com.cookie.mobile

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class AuthCoordinatorTest {
    private class Store : SecureSessionStore {
        var state = SessionState()
        var failNext = false
        override suspend fun load() = state
        override suspend fun replace(state: SessionState) {
            if (failNext) {
                failNext = false
                error("storage unavailable")
            }
            this.state = state
        }
    }

    private val store = Store()
    private val cleared = mutableListOf<String>()
    private val requests = CopyOnWriteArrayList<String>()
    private val rotations = AtomicInteger()
    private val secret = "A".repeat(43)
    private val first = "00000000-0000-7000-8000-000000000001"
    private val second = "00000000-0000-7000-8000-000000000002"
    private val pair = """"accessToken":"access-test","accessTokenExpiresIn":900,"refreshToken":"refresh-test","refreshTokenExpiresIn":86400"""

    private fun scenario(block: suspend (() -> AuthCoordinator) -> Unit) = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/") { exchange ->
            val route = exchange.requestURI.path.substringAfter("/v1/")
            val requestBody = exchange.requestBody.bufferedReader().use { it.readText() }
            val key = exchange.requestHeaders.getFirst("Idempotency-Key")
            requests += "$route|$key|$requestBody"
            val (status, body) = when (route) {
                "auth/email/login" -> {
                    val id = if ("other@" in requestBody) second else first
                    200 to """{$pair,"user":{"id":"$id"}}"""
                }
                "auth/refresh" -> when (rotations.incrementAndGet()) {
                    1 -> {
                        exchange.responseHeaders.add("Retry-After", "7")
                        503 to "{}"
                    }
                    2, 3 -> 200 to """{$pair}"""
                    else -> 401 to "{}"
                }
                "auth/account-deletion-requests" -> 503 to "{}"
                "auth/account-deletion-status" -> 200 to
                    """{"deletionRequestId":"$second","status":"DELETION_PENDING","requestedAt":"2026-03-01T00:00:00Z"}"""
                "auth/logout" -> 204 to ""
                else -> 503 to "{}"
            }
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, if (status == 204) -1 else bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val client = HttpClient(CIO) { install(ContentNegotiation) { json() } }
        try {
            block {
                AuthCoordinator("http://127.0.0.1:${server.address.port}/v1", client, store, { secret }) { cleared.add(it) }
            }
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun retrySurvivesProcessDeathFailedStorageAndConcurrentUnauthorizedResponses() = scenario { create ->
        val original = create()
        val bearer = original.login("one@example.org", "synthetic-password", null, "123456")
        val problem = assertFailsWith<AuthFailure> { original.access(bearer) }
        assertEquals(7L, problem.retryAfterSeconds)
        assertFalse(bearer.toString().contains("access-test"))
        val key = assertNotNull(store.state.login?.operationKey)
        assertEquals('4', Uuid.parse(key).toString()[14])
        assertFalse(store.state.login.toString().contains("refresh-test"))
        store.failNext = true
        assertFailsWith<IllegalStateException> { create().access() }
        assertEquals(key, store.state.login?.operationKey)
        val restarted = create()
        val results = coroutineScope { List(8) { async { restarted.access(bearer) } }.awaitAll() }
        results.forEach { assertSame(results.first(), it) }
        assertEquals(3, rotations.get())
        assertEquals(1, requests.filter { it.startsWith("auth/refresh") }.toSet().size)
        assertNull(store.state.login?.operationKey)
        assertEquals(401, assertFailsWith<AuthFailure> { restarted.access(results.first()) }.status)
        assertNull(store.state.login)
        assertEquals(listOf(first), cleared)
    }

    @Test
    fun lateCredentialChangeDoesNotClearANewLoginForTheSameOwner() = scenario { create ->
        val auth = create()
        val previous = auth.login("one@example.org", "synthetic-password", null)
        auth.logout()
        val current = auth.login("one@example.org", "synthetic-password", null)
        auth.credentialsChanged(previous)
        assertEquals(first, store.state.login?.owner)
        assertSame(current, auth.access())
        assertEquals(listOf(first), cleared)
    }

    @Test
    fun aRejectedRequestCannotRetryAsANewLoginForTheSameOwner() = scenario { create ->
        val auth = create()
        val previous = auth.login("one@example.org", "synthetic-password", null)
        auth.logout()
        val current = auth.login("one@example.org", "synthetic-password", null)
        assertEquals(401, assertFailsWith<AuthFailure> { auth.access(previous) }.status)
        assertSame(current, auth.access())
        assertEquals(0, rotations.get())
    }

    @Test
    fun credentialChangeStillClearsTheOriginalLoginAfterRefresh() = scenario { create ->
        val auth = create()
        val previous = auth.login("one@example.org", "synthetic-password", null)
        rotations.set(1)
        val refreshed = auth.access(previous)
        assertSame(refreshed, auth.access(previous))
        auth.credentialsChanged(previous)
        assertNull(store.state.login)
        assertEquals(listOf(first), cleared)
    }

    @Test
    fun aLostDeletionResultIsResolvedWithoutRestoringTheRevokedLogin() = scenario { create ->
        val auth = create()
        val bearer = auth.login("one@example.org", "synthetic-password", null)
        assertFailsWith<AuthFailure> { auth.requestDeletion(bearer, "synthetic-password") }
        val marker = assertNotNull(store.state.deletion)
        assertTrue(requests.last().contains(marker.statusSecret))
        assertTrue(requests.last().contains(marker.key))
        assertFalse(marker.toString().contains(secret))
        assertEquals(second, create().deletionStatus()?.deletionRequestId)
        assertEquals(0, rotations.get())
        assertNull(store.state.login)
        assertEquals(listOf(first), cleared)
        val other = create()
        other.login("other@example.org", "another-password", null)
        assertNull(other.deletionStatus())
        other.credentialsChanged(bearer)
        assertEquals(second, store.state.login?.owner)
        assertEquals(401, assertFailsWith<AuthFailure> { other.access(bearer) }.status)
    }

    @Test
    fun restartBeforeLogoutRefreshesForPushUnregistration() = scenario { create ->
        create().login("one@example.org", "synthetic-password", null)
        rotations.set(1)
        val result = create().logout(second)
        assertTrue(requests[1].startsWith("auth/refresh"))
        assertTrue(requests[2].startsWith("notifications/"))
        assertTrue(requests[3].startsWith("auth/logout"))
        assertFalse(result.pushRemoved)
        assertTrue(result.serverRevoked)
        assertNull(store.state.login)
    }

    @Test
    fun pushFailureDoesNotPreventLogoutOrExposeThePreviousAccount() = scenario { create ->
        val auth = create()
        auth.login("one@example.org", "synthetic-password", null)
        val result = auth.logout(second)
        assertTrue(requests[1].startsWith("notifications/"))
        assertTrue(requests.last().startsWith("auth/logout"))
        assertFalse(result.pushRemoved)
        assertTrue(result.serverRevoked)
        assertNull(store.state.login)
        assertEquals(listOf(first), cleared)
    }
}
