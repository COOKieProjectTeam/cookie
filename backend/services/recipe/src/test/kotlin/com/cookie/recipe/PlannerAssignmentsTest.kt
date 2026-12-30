package com.cookie.recipe

import com.cookie.meal_planner.client.MealPlannerClient
import com.cookie.meal_planner.client.PlannerRemoteFailure
import com.cookie.recipe.config.RecipeProperties
import com.cookie.recipe.domain.Selection
import com.cookie.recipe.persistence.PlannerAssignments
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.mock.env.MockEnvironment
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class PlannerAssignmentsTest {
    @Test
    fun onlyReadThePinnedCookUsingBothCredentials() {
        val user=UUID.randomUUID()
        val cook=UUID.randomUUID()
        val recipe=UUID.randomUUID()
        val requests=AtomicInteger()
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val expiry=Instant.parse("2027-01-01T10:00:00Z")
        server.createContext("/") { exchange ->
            exchange.use {
                check(requests.incrementAndGet()==1)
                check(it.requestMethod=="GET" && it.requestURI.toString()=="/internal/v1/planned-cooks/$cook?accountId=$user")
                check(it.requestHeaders["Authorization"]==listOf("Bearer workload"))
                check(it.requestHeaders["X-Cookie-User-Token"]==listOf("delegated"))
                val response="""{"accountId":"$user","plannedCookId":"$cook","planId":"${UUID.randomUUID()}",
                    "revision":7,"selection":{"recipeId":"$recipe","recipeVersion":2,"variantId":"${UUID.randomUUID()}",
                    "excludedLineIds":[],"choiceSelections":[],"quantitySteps":[]},"requestedServings":1,
                    "selectionDigest":"${"a".repeat(64)}","reviewDigest":"${"b".repeat(64)}",
                    "validUntil":"$expiry","periodId":"${UUID.randomUUID()}"}""".toByteArray()
                it.responseHeaders.add("Content-Type","application/json")
                it.sendResponseHeaders(200,response.size.toLong())
                it.responseBody.write(response)
            }
        }
        server.start()
        try {
            val settings=RecipeProperties().apply { plannerOrigin="http://127.0.0.1:${server.address.port}" }
            val mapper=JsonMapper.builder().findAndAddModules().build()
            val reader=PlannerAssignments(settings,MockEnvironment().apply { setActiveProfiles("test") },mapper)
            fun read()=reader.read(cook,user,"workload","delegated",null)
            // While the provider branch is independent, an old client must never issue a reservation.
            if (MealPlannerClient::class.java.methods.none { it.name=="getPlannedCookAssignment" }) {
                check(assertThrows<PlannerRemoteFailure> { read() }.status==503 && requests.get()==0)
                return
            }
            val assignment=read()
            val selection=mapper.treeToValue(assignment.path("selection"),Selection::class.java)
            check(selection.recipeId==recipe && selection.recipeVersion==2L)
            check(assignment.id("accountId")==user && assignment.id("plannedCookId")==cook)
            check(Instant.parse(assignment.text("validUntil"))==expiry && requests.get()==1)
        } finally { server.stop(0) }
    }
}
