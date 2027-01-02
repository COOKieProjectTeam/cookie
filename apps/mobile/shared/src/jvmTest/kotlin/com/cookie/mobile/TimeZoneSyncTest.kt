package com.cookie.mobile

import com.cookie.mobile.generated.api.HealthApi
import com.cookie.mobile.generated.api.ProfileApi
import com.sun.net.httpserver.HttpServer
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.*

class TimeZoneSyncTest {
    private val owner = UUID.randomUUID().toString()
    private val phone = AtomicReference("Europe/London")
    private val calls = CopyOnWriteArrayList<String>()
    private val keys = CopyOnWriteArrayList<String>()
    private val patches = CopyOnWriteArrayList<JsonObject>()
    private val store = object : SecureGoalStore {
        override suspend fun load(owner: String): PendingGoalCommand? = null
        override suspend fun replace(owner: String, pending: PendingGoalCommand?) = error("No queued timezone patches")
    }

    private fun profile(version: Long, zone: String, id: String = owner) =
        """{"userId":"$id","sex":null,"birthDate":null,"heightCm":null,"activityLevel":null,
           "timezone":"$zone","locale":"ru","dietPreferences":["GLUTEN_FREE"],"allergies":["MILK"],
           "onboardingCompleted":false,"version":$version,"nextStep":"PROFILE"}"""

    private fun runClient(replies: (Int) -> Pair<Int, String>, test: suspend GoalOnboarding.() -> Unit) = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/me/profile") { exchange ->
            calls.add(exchange.requestMethod)
            if (exchange.requestMethod == "PATCH") {
                patches.add(Json.parseToJsonElement(exchange.requestBody.reader().readText()).jsonObject)
                keys.add(exchange.requestHeaders.getFirst("Idempotency-Key"))
            }
            val (code, response) = replies(calls.size)
            exchange.responseHeaders.set("Content-Type", "application/json")
            val bytes = response.toByteArray()
            exchange.sendResponseHeaders(code, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val engine = CIO.create()
        try {
            val url = "http://127.0.0.1:${server.address.port}/v1"
            val user = ProfileApi(baseUrl = url, httpClientEngine = engine).apply { setBearerToken("test") }
            GoalOnboarding(owner, user, HealthApi(baseUrl = url, httpClientEngine = engine), store, phone::get).test()
        } finally {
            engine.close()
            server.stop(0)
        }
    }

    @Test fun conflictRereadsBothSidesAndOnlyWritesZoneAndVersion() = runClient({ n ->
        when (n) {
            1 -> 200 to profile(1, "UTC")
            2 -> {
                phone.set("Europe/Paris")
                409 to """{"code":"VERSION_CONFLICT"}"""
            }
            3 -> 200 to profile(2, "UTC")
            else -> 200 to profile(3, "Europe/Paris")
        }
    }) {
        val result = (resume() as OnboardingStep.ProfileRequired).profile
        assertEquals(3L, result.version)
        assertEquals("Europe/Paris", result.timezone)
        withTimeout(5000) { activeSteps().first() }
        assertEquals(listOf("GET","PATCH","GET","PATCH","GET"), calls.toList())
        assertEquals(2, keys.distinct().size)
        keys.forEach { assertEquals(4, UUID.fromString(it).version()) }
        assertEquals(listOf("Europe/London","Europe/Paris"), patches.map { it.getValue("timezone").jsonPrimitive.content })
        assertEquals(listOf(1,2), patches.map { it.getValue("version").jsonPrimitive.int })
        patches.forEach { assertEquals(setOf("version", "timezone"), it.keys) }
    }

    @Test fun lostReplyAndOfflineTravelNeverReplayTheOldZone() = runClient({ n ->
        when (n) {
            1 -> 200 to profile(1, "UTC")
            2 -> {
                phone.set("Asia/Tokyo")
                // Committed, but connection ended before a complete JSON response reached the app.
                200 to "{"
            }
            3 -> 200 to profile(2, "Europe/London")
            else -> 200 to profile(3, "Asia/Tokyo")
        }
    }) {
        withTimeout(5000) { activeSteps().first() }
        assertEquals(listOf("GET","PATCH","GET","PATCH"), calls.toList())
        assertEquals(listOf("Europe/London","Asia/Tokyo"), patches.map { it.getValue("timezone").jsonPrimitive.content })
    }

    @Test fun repeatedSignalsAndUnsupportedOffsetNeverWrite() = runClient({ 200 to profile(5, "Europe/London") }) {
        resume()
        withTimeout(5000) { activeSteps().first() }
        phone.set("+03:00")
        resume()
        assertTrue(patches.isEmpty())
    }

    @Test fun zoneChangesDuringAnActiveSessionAndStopsOnCancellation() = runClient({ n ->
        when (n) {
            1, 2 -> 200 to profile(4, "Europe/London")
            else -> 200 to profile(5, "Asia/Tokyo")
        }
    }) {
        val versions = mutableListOf<Long>()
        withTimeout(15000) {
            activeSteps().take(2).collect { step ->
                versions += (step as OnboardingStep.ProfileRequired).profile.version
                phone.set("Asia/Tokyo")
            }
        }
        assertEquals(listOf(4L, 5L), versions)
        assertEquals(listOf("GET","GET","PATCH"), calls.toList())
    }

    @Test fun foreignProfileCannotReceiveDeviceZone() = runClient({ 200 to profile(3, "UTC", UUID.randomUUID().toString()) }) {
        assertFailsWith<IllegalStateException> { resume() }
        assertTrue(patches.isEmpty())
    }
}
