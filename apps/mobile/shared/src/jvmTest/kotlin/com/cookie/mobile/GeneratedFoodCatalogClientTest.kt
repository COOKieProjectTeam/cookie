package com.cookie.mobile

import com.cookie.mobile.generated.api.FoodApi
import com.cookie.mobile.generated.model.Amount
import com.cookie.mobile.generated.model.DishInput
import com.cookie.mobile.generated.model.FoodEntryInput
import com.cookie.mobile.generated.model.FoodRef
import com.cookie.mobile.generated.model.NutritionInput
import com.sun.net.httpserver.HttpServer
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import com.cookie.mobile.food.*
import kotlin.test.*

class GeneratedFoodCatalogClientTest {
    @Test fun cardRequestsSendTheConfiguredBearerToken() = runBlocking {
        val authorization = CompletableFuture<String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/foods/barcodes/001") { exchange ->
            authorization.complete(exchange.requestHeaders.getFirst("Authorization"))
            exchange.responseHeaders.set("Content-Type", "application/json")
            val response = "{}".toByteArray()
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.createContext("/v1/foods/search") { exchange ->
            val response = """{"items":[],"nextCursor":null,"partial":false}""".toByteArray()
            exchange.responseHeaders.set("Content-Type","application/json")
            exchange.sendResponseHeaders(200,response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        val engine = CIO.create()
        try {
            val client = FoodApi(baseUrl = "http://127.0.0.1:${server.address.port}/v1", httpClientEngine = engine)
            client.setBearerToken("synthetic-test-token")
            assertEquals(false, client.searchFoods("молоко").body().partial)
            assertEquals(200, client.getFoodByBarcode("001").status)
            assertEquals("Bearer synthetic-test-token", authorization.get(5, TimeUnit.SECONDS))
        } finally {
            engine.close()
            server.stop(0)
        }
    }

    @Test fun errorsUseStatusAndCodeAndKeepCancellation() = runBlocking<Unit> {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val id = java.util.UUID.randomUUID().toString()
        server.createContext("/v1/") { exchange ->
            val route = exchange.requestURI.path
            val code = if (route.endsWith("2")) "PRIVATE_MARKER" else "RATE_LIMITED"
            val response = when {
                route.endsWith("3") -> ""
                else -> """{"code":"$code","requestId":"$id"}"""
            }.toByteArray()
            exchange.responseHeaders.add("Content-Type","application/json")
            exchange.responseHeaders.add("Retry-After",if (route.endsWith("2")) "-1" else "90")
            val status = if (route.endsWith("4")) 400 else 429
            exchange.sendResponseHeaders(status,response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        val engine = CIO.create()
        try {
            val url = "http://127.0.0.1:" + server.address.port + "/v1"
            val api = FoodApi(baseUrl=url,httpClientEngine=engine)
            val limit = assertFailsWith<CatalogRequestFailure> { api.search("йогурт") }
            assertEquals(FoodProblem.LIMITED,limit.problem)
            assertEquals(90L,limit.retryAfterSeconds)
            assertEquals(id,limit.requestId)
            for (key in listOf("2","3","4")) {
                val error = assertFailsWith<CatalogRequestFailure> { api.card(key) }
                assertEquals(FoodProblem.OTHER,error.problem)
                assertFalse(error.message!!.contains("PRIVATE_MARKER"))
                if (key != "3") assertNull(error.retryAfterSeconds)
            }
            assertFailsWith<kotlinx.coroutines.CancellationException> {
                catalogCall<Unit> { throw kotlinx.coroutines.CancellationException("cancelled") }
            }
        } finally { engine.close(); server.stop(0) }
    }

    @Test fun createAndAddUseTheSameConfirmationContract() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val id = java.util.UUID.randomUUID().toString()
        val conflict = "VERSION_OR_IDEMPOTENCY_CONFLICT"
        val answer = java.util.concurrent.atomic.AtomicReference(201 to "")
        val nutrients = """{"calories":"64","proteinG":null,"fatG":null,"carbsG":null,"fiberG":null}"""
        val item = """{"id":"$id","source":{"type":"MANUAL"},"name":"Йогурт","baseUnit":"G",
            "amount":{"value":100,"unit":"G"},"nutritionPer100":$nutrients,"nutrition":$nutrients,"version":1}"""
        val dish = """{"id":"$id","mealId":"$id","name":null,"photos":[],"items":[$item],"nutrition":$nutrients,"version":1}"""
        val created = """{"meal":{"id":"$id","localDate":"2026-12-12","eatenAt":"2026-12-12T10:00:00Z",
            "timezone":"UTC","dishes":[$dish],"nutrition":$nutrients,"version":1},"dayTotals":$nutrients}"""
        server.createContext("/v1/diary/meals") { exchange ->
            val (status, code) = answer.get()
            val response = when {
                status >= 400 -> """{"code":"$code","message":"PRIVATE_MARKER"}"""
                exchange.requestURI.path.endsWith("/dishes") -> dish
                else -> created
            }.toByteArray()
            exchange.responseHeaders.add("Content-Type","application/json")
            exchange.sendResponseHeaders(status, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        val engine = CIO.create()
        try {
            val commands = FoodCommands("http://127.0.0.1:" + server.address.port + "/v1", engine, "test")
            val items = listOf(FoodEntryInput(FoodRef(FoodRef.Type.MANUAL), "Йогурт",
                FoodEntryInput.BaseUnit.G, Amount(100.0, Amount.Unit.G), NutritionInput(64.0)))
            val add = confirmFoods(items, 0)
            val create = confirmMeal(listOf(DishInput(items = items)), kotlinx.datetime.LocalDate.parse("2026-12-12"),
                kotlin.time.Instant.parse("2026-12-12T10:00:00Z"), "UTC")
            for (success in listOf(201, 200)) {
                answer.set(success to "")
                val added = commands.add(id, add)
                val result = commands.create(create)
                assertEquals(success, added.status)
                assertEquals(success, result.status)
                assertEquals(id, added.body().mealId)
                assertEquals(id, result.body().meal.id)
            }
            for ((failure, code) in listOf(409 to conflict, 400 to conflict, 409 to "UNKNOWN")) {
                answer.set(failure to code)
                val errors = listOf(
                    assertFailsWith<FoodConfirmationFailure> { commands.add(id, add) },
                    assertFailsWith<FoodConfirmationFailure> { commands.create(create) },
                )
                for (error in errors) {
                    assertEquals(failure, error.status)
                    assertEquals(if (failure == 409 && code == conflict) FoodProblem.CONFLICT else FoodProblem.OTHER, error.problem)
                    assertEquals(error.problem.text, error.message)
                    assertFalse(error.message!!.contains("PRIVATE_MARKER"))
                }
            }
        } finally { engine.close(); server.stop(0) }
    }

}
