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
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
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

    private val clock = object : Clock {
        var time = Instant.parse("2026-03-01T00:00:00.900Z")
        override fun now() = time
    }
    private val store = Store()
    private val cleared = mutableListOf<String>()
    private val requests = CopyOnWriteArrayList<String>()
    private val rotations = AtomicInteger()
    private val secret = "A".repeat(43)
    private val otherSecret = "B".repeat(42) + "A"
    private val capabilities = AtomicInteger()
    private var refreshFailure = 503
    private var deletionStatus = 503
    private var acceptOther = false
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
                        refreshFailure to "{}"
                    }
                    2, 3 -> 200 to """{$pair}"""
                    else -> 401 to "{}"
                }
                "auth/account-deletion-requests" -> {
                    val available = secret in requestBody || acceptOther
                    val id = if (secret in requestBody) first else second
                    if (deletionStatus == 202) {
                        202 to """{"deletionRequestId":"$id","status":"DELETION_PENDING","requestedAt":"2026-03-01T00:00:00Z","statusAvailable":$available}"""
                    } else {
                        if (deletionStatus == 429 || deletionStatus == 503) exchange.responseHeaders.add("Retry-After", "7")
                        deletionStatus to "{}"
                    }
                }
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
                AuthCoordinator("http://127.0.0.1:${server.address.port}/v1", client, store, {
                    if (capabilities.getAndIncrement() == 0) secret else otherSecret
                }, clock) { cleared.add(it) }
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
        clock.time += 7.seconds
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
    fun concurrentRefreshAndRestartShare429Deadline() = pausedRefresh(429)

    @Test
    fun concurrentRefreshAndRestartShare503Deadline() = pausedRefresh(503)

    private fun pausedRefresh(status: Int) = scenario { create ->
        refreshFailure = status
        val auth = create()
        val expired = auth.login("one@example.org", "synthetic-password", null)
        val failures = coroutineScope {
            List(2) { async { runCatching { auth.access(expired) }.exceptionOrNull() } }.awaitAll()
        }
        assertEquals(1, rotations.get())
        assertTrue(failures.all { it is AuthFailure && it.status == status && it.retryAfterSeconds == 7L })
        val key = assertNotNull(store.state.login?.operationKey)
        val restarted = create()
        clock.time += 6999.milliseconds
        val remaining = assertFailsWith<AuthFailure> { restarted.access() }
        assertEquals(status, remaining.status)
        assertEquals(1L, remaining.retryAfterSeconds)
        assertEquals(1, rotations.get())
        assertEquals(key, store.state.login?.operationKey)
        clock.time += 1.milliseconds
        val results = coroutineScope { List(2) { async { restarted.access(expired) } }.awaitAll() }
        assertSame(results.first(), results.last())
        assertEquals(2, rotations.get())
        assertEquals(1, requests.filter { it.startsWith("auth/refresh") }.toSet().size)
        assertNull(store.state.login?.retry)
        assertNull(store.state.login?.operationKey)
    }

    @Test
    fun rejectedDeletionAndForgetDoNotDiscardPreviousOwnersReceipt() = scenario { create ->
        val auth = create()
        deletionStatus = 202
        val firstAccess = auth.login("one@example.org", "synthetic-password", null)
        assertTrue(auth.requestDeletion(firstAccess, "synthetic-password").statusAvailable == true)
        val other = create()
        val secondAccess = other.login("other@example.org", "another-password", null)
        assertNull(other.deletionStatus())
        deletionStatus = 401
        assertEquals(401, assertFailsWith<AuthFailure> { other.requestDeletion(secondAccess, "wrong") }.status)
        other.forgetReceipt(other.deletionReceipts().single())
        assertNull(other.deletionStatus())
        other.logout()
        assertNotNull(create().deletionStatus())
        assertTrue(requests.last().contains(secret))
    }

    @Test
    fun untrackableDeletionOnlyDropsTheRequestingOwnersReceipt() = scenario { create ->
        val auth = create()
        deletionStatus = 202
        val firstAccess = auth.login("one@example.org", "synthetic-password", null)
        assertTrue(auth.requestDeletion(firstAccess, "synthetic-password").statusAvailable == true)
        val secondAccess = auth.login("other@example.org", "another-password", null)
        assertFalse(auth.requestDeletion(secondAccess, "another-password").statusAvailable == true)
        assertNotNull(create().deletionStatus())
        assertTrue(requests.last().contains(secret))
    }

    @Test
    fun deletionRetryAlsoKeepsTheOriginalRequestAndDeadline() = scenario { create ->
        val auth = create()
        deletionStatus = 429
        val access = auth.login("one@example.org", "synthetic-password", null)
        repeat(2) {
            assertEquals(429, assertFailsWith<AuthFailure> { auth.requestDeletion(access, "synthetic-password") }.status)
        }
        assertEquals(1, requests.count { it.startsWith("auth/account-deletion-requests|") })
        val restarted = create()
        rotations.set(1)
        val fresh = restarted.access()
        assertEquals(429, assertFailsWith<AuthFailure> { restarted.requestDeletion(fresh, "synthetic-password") }.status)
        clock.time += 7.seconds
        deletionStatus = 503
        assertEquals(503, assertFailsWith<AuthFailure> { restarted.requestDeletion(fresh, "synthetic-password") }.status)
        deletionStatus = 202
        assertEquals(503, assertFailsWith<AuthFailure> { restarted.requestDeletion(fresh, "synthetic-password") }.status)
        clock.time += 7.seconds
        assertTrue(restarted.requestDeletion(fresh, "synthetic-password").statusAvailable == true)
        val sent = requests.filter { it.startsWith("auth/account-deletion-requests|") }
        assertEquals(3, sent.size)
        assertEquals(1, sent.toSet().size)
    }

    @Test
    fun rejectedDeletionAndLogoutKeepBothHandlesAndHideTheOtherOwnersSecret() = scenario { create ->
        val auth = create()
        deletionStatus = 202
        val firstAccess = auth.login("one@example.org", "synthetic-password", null)
        auth.requestDeletion(firstAccess, "synthetic-password")
        val firstId = auth.deletionReceipts().single()
        val secondAccess = auth.login("other@example.org", "another-password", null)
        deletionStatus = 401
        assertEquals(401, assertFailsWith<AuthFailure> { auth.requestDeletion(secondAccess, "wrong") }.status)
        val secondId = auth.deletionReceipts().single()
        assertFalse(firstId == secondId)
        val restarted = create()
        val previousCount = requests.size
        assertNull(restarted.deletionStatus(firstId))
        restarted.forgetReceipt(firstId)
        assertEquals(requests.size, previousCount)
        assertEquals(listOf(secondId), restarted.deletionReceipts())
        restarted.logout()
        val signedOut = create()
        assertEquals(setOf(firstId, secondId), signedOut.deletionReceipts().toSet())
        assertNull(signedOut.deletionStatus())
        assertNotNull(signedOut.deletionStatus(firstId))
        assertTrue(requests.last().contains(secret))
        signedOut.forgetReceipt(secondId)
        assertEquals(listOf(firstId), signedOut.deletionReceipts())
        assertNull(signedOut.deletionStatus(secondId))
    }

    @Test
    fun deletingOneAcceptedReceiptDoesNotDropAnother() = scenario { create ->
        val auth = create()
        acceptOther = true
        deletionStatus = 202
        val firstAccess = auth.login("one@example.org", "synthetic-password", null)
        auth.requestDeletion(firstAccess, "synthetic-password")
        val firstId = auth.deletionReceipts().single()
        val secondAccess = auth.login("other@example.org", "another-password", null)
        auth.requestDeletion(secondAccess, "another-password")
        val secondId = auth.deletionReceipts().single { it != firstId }
        assertNotNull(auth.deletionStatus(secondId))
        assertTrue(requests.last().contains(otherSecret))
        auth.forgetReceipt(firstId)
        assertEquals(listOf(secondId), create().deletionReceipts())
    }

    @Test
    fun logoutHonoursRefreshPauseAndStillRevokesTheSession() = scenario { create ->
        val auth = create()
        val access = auth.login("one@example.org", "synthetic-password", null)
        assertFailsWith<AuthFailure> { auth.access(access) }
        val result = create().logout(second)
        assertFalse(result.pushRemoved)
        assertTrue(result.serverRevoked)
        assertEquals(1, rotations.get())
        assertTrue(requests.last().startsWith("auth/logout"))
        assertNull(store.state.login)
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
        val marker = assertNotNull(store.state.deletions[first])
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
