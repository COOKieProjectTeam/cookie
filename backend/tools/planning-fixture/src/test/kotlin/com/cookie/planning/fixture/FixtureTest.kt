package com.cookie.planning.fixture

import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jwt.SignedJWT
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.*
import java.time.*
import java.util.UUID

class FixtureTest {
    private val now = Instant.parse("2026-12-13T10:00:00Z")
    private val account = UUID.fromString("019a0000-0000-7000-8000-000000000044")
    private val other = UUID.fromString("019a0000-0000-7000-8000-000000000045")
    private val period = UUID.randomUUID()
    private val mapper = JsonMapper.builder().build()
    private val calendar = mapOf("scope" to "user.planning.calendar", "accountId" to account,
        "subscriptionPeriodId" to period, "revision" to 1)
    private val duty = calendar + mapOf("scope" to "user.planning.scheduled", "jobId" to UUID.randomUUID(),
        "cycleId" to UUID.randomUUID(), "grantId" to UUID.randomUUID(),
        "weekStart" to "2026-12-14", "weekEnd" to "2026-12-20")

    @TempDir lateinit var dir: Path
    private val path get() = dir.resolve("periods.json")
    private val fixture by lazy {
        Fixture(path, ECKeyGenerator(Curve.P_256).keyID("issuer").generate(), Clock.fixed(now, ZoneOffset.UTC))
    }

    private fun write(status: String = "ACTIVE", revision: Int = 1, end: Instant = now.plusSeconds(75)) {
        Files.write(path, mapper.writeValueAsBytes(listOf(account, other).map {
            mapOf("status" to status, "revision" to revision, "accountId" to it,
                "subscriptionPeriodId" to period, "validFrom" to now.minusSeconds(1).toString(),
                "validUntil" to end.toString())
        }))
    }

    private fun issue(body: Map<String, Any>) =
        SignedJWT.parse(fixture.issue(mapper.readTree(mapper.writeValueAsBytes(body)))).jwtClaimsSet

    @Test fun plannerSuppliesJobWithoutPrecomputedAssignments() {
        write()
        val claims = issue(duty)
        assertEquals(listOf("user"), claims.audience)
        for (field in listOf("jobId", "cycleId", "grantId", "weekStart", "weekEnd")) {
            assertEquals(duty[field].toString(), claims.getStringClaim(field))
        }
        assertEquals(listOf("recipe"), issue(duty + ("scope" to "recipe.planning.resolve")).audience)
        assertEquals(listOf("health"), issue(duty + ("scope" to "health.planning.scheduled")).audience)
        assertEquals(listOf("meal_planner"), issue(duty + ("scope" to "meal_planner.publish")).audience)
    }

    @Test fun revisionRenewalAndWithdrawal() {
        write()
        val claims = issue(calendar)
        assertEquals(now.plusSeconds(75), claims.expirationTime.toInstant())
        assertEquals(period.toString(), claims.getStringClaim("grantId"))
        assertNull(claims.getStringClaim("jobId"))
        assertThrows<IllegalArgumentException> { issue(calendar + ("subscriptionPeriodId" to UUID.randomUUID())) }
        write(revision = 2, end = now.plusSeconds(3600))
        assertThrows<IllegalArgumentException> { issue(calendar) }
        val renewed = calendar + ("revision" to 2)
        assertEquals(now.plusSeconds(240), issue(renewed).expirationTime.toInstant())
        write(revision = 2, end = now)
        assertThrows<IllegalArgumentException> { issue(renewed) }
        for (status in listOf("REVOKED", "EXPIRED")) {
            write(status, 3)
            assertThrows<IllegalArgumentException> { issue(calendar + ("revision" to 3)) }
        }
    }

    @Test fun jobBindingCannotMoveBetweenAccountsOrWeeks() {
        write()
        issue(duty)
        for (change in listOf(mapOf("accountId" to other), mapOf("cycleId" to UUID.randomUUID()),
            mapOf("grantId" to UUID.randomUUID()), mapOf("weekStart" to "2026-12-15", "weekEnd" to "2026-12-21"))) {
            assertThrows<IllegalArgumentException> { issue(duty + change) }
        }
        write(revision = 2)
        assertThrows<IllegalArgumentException> { issue(duty) }
        issue(duty + ("revision" to 2))
    }

    @Test fun issuerBoundsRequestedDatesAndScopes() {
        write()
        fun starting(date: String) = duty + mapOf("jobId" to UUID.randomUUID(), "weekStart" to date,
            "weekEnd" to LocalDate.parse(date).plusDays(6).toString())
        issue(starting("2026-12-13")) // tomorrow at UTC-12
        issue(starting("2026-12-17")) // three days ahead at UTC+14
        assertThrows<IllegalArgumentException> { issue(starting("2026-12-12")) }
        assertThrows<IllegalArgumentException> { issue(starting("2026-12-18")) }
        assertThrows<IllegalArgumentException> { issue(duty + ("weekEnd" to "2026-12-21")) }
        assertThrows<IllegalArgumentException> { issue(duty + ("scope" to "user.planning.calendar")) }
        assertThrows<IllegalArgumentException> { issue(duty + ("scope" to "unknown")) }
        assertThrows<IllegalArgumentException> { issue(duty - "jobId") }
    }

    @Test fun unchangedManifestReturnsEmptyChanges() {
        write()
        val initial = fixture.changes("")
        val cursor = initial.getValue("cursor") as String
        assertEquals(64, cursor.length)
        assertEquals(2, (initial["changes"] as JsonNode).size())
        assertEquals(0, (fixture.changes(cursor)["changes"] as JsonNode).size())
        write("REVOKED", 2)
        val changed = fixture.changes(cursor)
        assertEquals("REVOKED", (changed["changes"] as JsonNode).first().path("status").asString())
        assertThrows<IllegalArgumentException> { fixture.changes("invalid") }
    }

    @Test fun recipeAndPlannerCredentialsAreIsolatedOverHttp() {
        write()
        val planner = UUID.randomUUID().toString()
        val recipe = UUID.randomUUID().toString()
        val server = serve(fixture, planner, recipe, 0)
        try {
            HttpClient.newHttpClient().use { client ->
                fun call(path: String, credential: String, body: Map<String, Any>? = null, status: Int = 200): JsonNode {
                    val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${server.address.port}/$path"))
                        .timeout(Duration.ofSeconds(5)).header("Authorization", "Bearer $credential")
                    if (body != null) request.POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body)))
                    val response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray())
                    assertEquals(status, response.statusCode())
                    return if (status == 200) mapper.readTree(response.body()) else mapper.nullNode()
                }
                val cursor = call("changes?after=", planner).path("cursor").asString()
                assertEquals(0, call("changes?after=$cursor", planner).path("changes").size())
                call("changes?after=$cursor", recipe, status = 401)
                call("periods", planner, status = 403)
                call("grant", recipe, duty, 401)
                call("grant", planner, duty)
                val start = mapOf("accountId" to account, "periodId" to period)
                call("planned-start", planner, start, 401)
                assertEquals(now.plusSeconds(30).toString(), call("planned-start", recipe, start).path("validUntil").asString())
                write("REVOKED", 2)
                call("planned-start", recipe, start, 403)
                call("grant", planner, duty + ("revision" to 2), 403)
            }
        } finally {
            server.stop(0)
        }
    }
}
