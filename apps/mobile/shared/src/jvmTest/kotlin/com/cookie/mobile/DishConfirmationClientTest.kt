package com.cookie.mobile

import com.cookie.mobile.food.*
import com.cookie.mobile.generated.api.DiaryApi
import com.cookie.mobile.generated.model.*
import com.sun.net.httpserver.HttpServer
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*

class DishConfirmationClientTest {
    @Test fun generatedHttpUsesOneKeyAndOmitsUnknowns() = runBlocking {
        val bodies = CopyOnWriteArrayList<String>()
        val mid = UUID.randomUUID().toString()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/v1/diary/meals/$mid/dishes") { exchange ->
            if (exchange.requestHeaders.getFirst("Authorization") == "Bearer test")
                bodies.add(exchange.requestBody.readAllBytes().decodeToString())
            exchange.responseHeaders.add("Content-Type","application/json")
            val result = """{"id":"${UUID.randomUUID()}","mealId":"$mid","name":null,"photos":[],"items":[],
                "version":1,"nutrition":{"calories":"64.000","proteinG":null,"fatG":null,"carbsG":"12","fiberG":"3"}}"""
                .encodeToByteArray()
            exchange.sendResponseHeaders(if (bodies.size == 1) 201 else 200,result.size.toLong())
            exchange.responseBody.use { it.write(result) }
        }
        server.start()
        val engine = CIO.create()
        try {
            val api = DiaryApi(baseUrl="http://127.0.0.1:${server.address.port}/v1",httpClientEngine=engine,
                jsonSerializer=foodCommandJson)
            api.setBearerToken("test")
            val food = FoodEntryInput(FoodRef(FoodRef.Type.OPEN_FOOD_FACTS,barcode="001"),"Тест",
                FoodEntryInput.BaseUnit.G,Amount(100.0,Amount.Unit.G),NutritionInput(64.000001,totalCarbohydrateG=15.0,fiberG=3.0))
            val cmd = confirmFoods(listOf(food),0)
            assertEquals(4,UUID.fromString(cmd.clientGeneratedId).version())
            assertEquals(201,api.addDishToMeal(mid,cmd).status)
            val retry = api.addDishToMeal(mid,cmd)
            assertEquals(200,retry.status)
            assertNull(retry.body().name)
            assertEquals(2,bodies.size)
            assertEquals(bodies[0],bodies[1])
            val doc = Json.parseToJsonElement(bodies.first()).jsonObject
            assertEquals(setOf("clientGeneratedId","items"),doc.keys)
            val item = doc.getValue("items").jsonArray.single().jsonObject
            assertFalse("serving" in item)
            assertEquals(setOf("type","barcode"),item.getValue("source").jsonObject.keys)
            val n = item.getValue("nutritionPer100").jsonObject
            assertEquals(setOf("calories","totalCarbohydrateG","fiberG"),n.keys)
            assertEquals("64.000001",n.getValue("calories").toString())
            assertFails { confirmFoods(List(101) { food },0) }
            assertFails { confirmFoods(listOf(food),50) }
            val photo = UUID.randomUUID().toString()
            val ids = mutableListOf(photo)
            val attached = confirmFoods(listOf(food), 0, mediaIds = ids)
            ids.clear()
            api.addDishToMeal(mid, attached)
            api.addDishToMeal(mid, attached)
            assertEquals(4, bodies.size)
            assertEquals(bodies[2], bodies[3])
            assertEquals(photo, Json.parseToJsonElement(bodies[2]).jsonObject.getValue("mediaIds").jsonArray.single().jsonPrimitive.content)
            val compact = photo.replace("-", "")
            assertEquals(listOf(photo), confirmFoods(listOf(food), 0, mediaIds = listOf(compact)).mediaIds)
            assertFails { confirmFoods(listOf(food), 0, mediaIds = listOf(photo, compact)) }
            val meal = confirmMeal(
                listOf(DishInput(items = listOf(food), mediaIds = listOf(compact))),
                kotlinx.datetime.LocalDate.parse("2026-12-12"), kotlin.time.Instant.parse("2026-12-12T10:00:00Z"), "UTC",
            )
            assertEquals(listOf(photo), meal.dishes.single().mediaIds)
            Unit
        } finally {
            engine.close()
            server.stop(0)
        }
    }
}
