package com.cookie.meal_planner.integration

import com.cookie.meal_planner.MealPlannerFailure
import com.cookie.meal_planner.application.*
import com.cookie.meal_planner.config.MealPlannerProperties
import com.cookie.platform.web.BoundedHttpExchange
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.time.Duration

/** Dev-only external issuer. Access delivery and the issuance of scoped credentials are independent. */
@Component
class FixtureEntitlements(
    properties: MealPlannerProperties, environment: Environment, private val mapper: ObjectMapper,
) : PlanningGrantProvider {
    private val secret = properties.fixtureCredential
    private val origin = properties.fixtureOrigin.takeIf(String::isNotBlank)?.let(URI::create)
    private val timeout = Duration.ofSeconds(3)
    private val exchange = BoundedHttpExchange(HttpClient.newBuilder().connectTimeout(timeout)
        .followRedirects(HttpClient.Redirect.NEVER).build())

    init {
        require((origin == null) == secret.isEmpty())
        if (origin != null) {
            require(environment.activeProfiles.isNotEmpty() && environment.activeProfiles.all { it in setOf("test","dev") })
            require(secret.length >= 32 && origin.host != null && origin.userInfo == null && origin.query == null &&
                origin.fragment == null && origin.path in setOf("", "/"))
            require(origin.scheme == "https" || (origin.scheme == "http" && origin.host in setOf("localhost","127.0.0.1","[::1]")))
        }
    }

    private fun <T> read(path: String, data: Any?, decode: (ByteArray) -> T): T {
        val endpoint = origin ?: throw MealPlannerFailure("ENTITLEMENT_UNAVAILABLE",503)
        try {
            val request = HttpRequest.newBuilder(endpoint.resolve(path)).timeout(timeout)
                .header("Authorization","Bearer $secret")
            if (data != null) request.header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(data)))
            val response = exchange.send(request.build(), timeout, 262144)
            if (response.statusCode()==403) throw MealPlannerFailure("GRANT_DENIED",403)
            check(response.statusCode()==200)
            return decode(response.body())
        } catch (failure: MealPlannerFailure) {
            throw failure
        } catch (_: Exception) {
            throw MealPlannerFailure("ENTITLEMENT_UNAVAILABLE",503)
        }
    }

    data class Batch(val cursor: String, val changes: List<PlanningPeriod>)

    fun changes(after: String) = read("/changes?after=$after",null) { bytes ->
        mapper.readValue(bytes,Batch::class.java).also {
            require(it.cursor.matches(Regex("[0-9a-f]{64}")))
            require(it.changes.distinctBy(PlanningPeriod::accountId).size == it.changes.size)
        }
    }

    override fun grant(period: PlanningPeriod, duty: Duty?, scope: String): String {
        val request = mutableMapOf<String, Any>("accountId" to period.accountId,
            "subscriptionPeriodId" to period.subscriptionPeriodId,"revision" to period.revision,"scope" to scope)
        if (duty != null) {
            request.putAll(mapOf("jobId" to duty.jobId,"grantId" to duty.grantId,"cycleId" to duty.cycleId,
                "weekStart" to duty.weekStart.toString(),"weekEnd" to duty.weekEnd.toString()))
        }
        return read("/grant",request) { bytes ->
            mapper.readTree(bytes).path("token").asString("").also { require(it.isNotBlank()) }
        }
    }
}
