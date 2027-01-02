package com.cookie.nutrition

import com.cookie.media.client.generated.model.ResolveMediaRequest.Purpose
import com.cookie.media.client.generated.model.ResolvedMedia
import com.cookie.mobile.food.AddEntry
import com.cookie.mobile.food.ConsumeDish
import com.cookie.mobile.food.FoodCommands
import com.cookie.mobile.food.FoodConfirmationFailure
import com.cookie.mobile.food.FoodProblem
import com.cookie.mobile.food.SaveDish
import com.cookie.mobile.food.foodCommandJson
import com.cookie.mobile.generated.model.SavedDishInput
import com.cookie.platform.postgres.CommitMarkerReader
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.*
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Date
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit

@Tag("integration")
@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties=[
    "cookie.nutrition.outbox-delay=3600000","cookie.nutrition.consumer-delay=3600000",
])
class NutritionIntegrationTest {
    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods=false)
    class ClockConfig {
        @org.springframework.context.annotation.Bean
        @org.springframework.context.annotation.Primary
        fun calendar() = TestDiaryCalendar()
    }
    @Autowired lateinit var calendar: TestDiaryCalendar
    @Autowired lateinit var service: NutritionService
    @Autowired lateinit var mapper: ObjectMapper
    @Autowired lateinit var outbox: NutritionOutbox
    @Autowired lateinit var natsConnection: NatsJetStreamConnection
    @Autowired lateinit var deletion: AccountDeletion
    @Autowired lateinit var consumer: DeletionConsumer
    @LocalServerPort var port: Int=0
    @org.junit.jupiter.api.BeforeEach fun isolateOutbox() { calendar.reset(); service.jdbc.update("DELETE FROM outbox_events") }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = ["addFoodEntry", "createSavedDish"])
    fun keyedCreatesAreAtomic(operation: String) {
        val u = user()
        val key = UUID.randomUUID().toString()
        val input = meal()
        val dish = input.at("/dishes/0")
        val item = operation == "addFoodEntry"
        val body = if (item) dish.at("/items/0") else dish
        fun target(owner: UUID): String {
            if (!item) return "/v1/saved-dishes"
            val id = call(owner,"createMeal",meal()).body!!.at("/meal/dishes/0/id").asString()
            return "/v1/diary/dishes/$id/items"
        }
        val path = target(u)
        val start = CyclicBarrier(3)
        val replies = Executors.newFixedThreadPool(3).use { pool ->
            List(3) { pool.submit<HttpResponse<String>> {
                start.await()
                http(u,"POST",path,body,key=key)
            } }.map { it.get() }
        }
        assertThat(replies.map { it.statusCode() }.sorted()).containsExactly(200,200,201)
        val id = replies.map { json(it.body()).path("id").asString() }.distinct().single()
        assertThat(http(u,"POST",path,raw=body.toString().replace("150","150.000"),key=key).statusCode()).isEqualTo(200)
        assertThat(http(u,"POST",path,(body.deepCopy() as ObjectNode).put("name","Changed"),key=key).statusCode()).isEqualTo(409)
        assertThat(http(u,"POST",path,body,key="invalid").statusCode()).isEqualTo(400)
        val other = user()
        assertThat(http(other,"POST",target(other),body,key=key).statusCode()).isEqualTo(201)
        if (item) {
            assertThat(http(other,"POST",path,body,key=UUID.randomUUID().toString()).statusCode()).isEqualTo(404)
            assertThat(events(u)).hasSize(4)
            assertThat(count(u,"progress_source_facts")).isEqualTo(2)
            val day = call(u,"getDiaryDay",null,"date" to "2026-10-21").body!!
            assertThat(day.at("/total/calories").decimalValue()).isEqualByComparingTo("300")
            assertThat(http(u,"POST",target(u),body,key=key).statusCode()).isEqualTo(409)
            assertThat(http(u,"POST","/v1/saved-dishes",dish,key=key).statusCode()).isEqualTo(201)
        } else {
            assertThat(count(u,"saved_dishes")).isOne()
        }
        val second = http(u,"POST",path,body,key=UUID.randomUUID().toString())
        assertThat(second.statusCode()).isEqualTo(201)
        assertThat(json(second.body()).path("id").asString()).isNotEqualTo(id)
        val resource = if (item) "/v1/diary/items/$id" else "$path/$id"
        assertThat(http(u,"PATCH",resource,json("""{"version":1,"name":"Edited"}""")).statusCode()).isEqualTo(200)
        assertThat(json(http(u,"POST",path,body,key=key).body()).path("name").asString()).isEqualTo("Edited")
        assertThat(http(u,"DELETE",resource,version=2).statusCode()).isEqualTo(204)
        assertThat(http(u,"POST",path,body,key=key).statusCode()).isEqualTo(409)
    }

    @Test fun movedMealRejectsStaleChildWrites() {
        val u = user()
        val created = call(u,"createMeal",meal()).body!!.path("meal")
        val dish = "/v1/diary/dishes/" + created.at("/dishes/0/id").asString()
        val item = "/v1/diary/items/" + created.at("/dishes/0/items/0/id").asString()
        calendar.set("2026-10-22T13:00:00Z")
        val move = json("""{"version":1,"eatenAt":"2026-10-22T12:00:00Z","localDate":"2026-10-22"}""")
        call(u,"updateMeal",move,"mealId" to created.path("id").asString())
        for (path in listOf(item,dish)) {
            assertThat(http(u,"DELETE",path,version=1).statusCode()).isEqualTo(409)
            assertThat(http(u,"PATCH",path,json("""{"version":1,"name":"Changed"}""")).statusCode()).isEqualTo(409)
        }
        val day = call(u,"getDiaryDay",null,"date" to "2026-10-22").body!!
        assertThat(day.at("/total/calories").decimalValue()).isEqualByComparingTo("150")
        assertThat(day.at("/meals/0/dishes/0/version").asInt()).isEqualTo(2)
        assertThat(events(u)).hasSize(5)
        assertThat(http(u,"DELETE",item,version=2).statusCode()).isEqualTo(204)
    }

    @Test fun consumeChecksSeenVersionAfterReplay() {
        val u = user()
        val input = meal() as ObjectNode
        val dish = input.at("/dishes/0") as ObjectNode
        val id = call(u,"createSavedDish",dish).body!!.path("id").asString()
        val path = "/v1/saved-dishes/$id"
        input.remove("dishes")
        input.put("expectedSavedDishVersion",1)
        (dish.at("/items/0/amount") as ObjectNode).put("value",300)
        call(u,"updateSavedDish",dish.put("version",1),"savedDishId" to id)
        fun consume() = http(u,"POST","$path/consume",input)
        assertThat(consume().statusCode()).isEqualTo(409)
        assertThat(count(u,"meals")).isZero()
        input.put("expectedSavedDishVersion",2)
        val first = consume()
        assertThat(first.statusCode()).isEqualTo(201)
        assertThat(json(first.body()).at("/nutrition/calories").asString().toBigDecimal()).isEqualByComparingTo("300")
        assertThat(http(u,"PATCH",path,json("""{"version":2,"name":"Other"}""")).statusCode()).isEqualTo(200)
        assertThat(consume().statusCode()).isEqualTo(200)
        assertThat(http(u,"DELETE",path,version=3).statusCode()).isEqualTo(204)
        assertThat(json(consume().body()).path("id")).isEqualTo(json(first.body()).path("id"))
        input.put("expectedSavedDishVersion",3)
        assertThat(consume().statusCode()).isEqualTo(409)
        assertThat(events(u)).hasSize(2)
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = ["G","ML"])
    fun pieceBaseChangeNeedsBothInputs(base: String) {
        val u = user()
        val input = meal()
        val item = input.at("/dishes/0/items/0") as ObjectNode
        item.put("baseUnit",base)
        item.set("serving",json("""{"name":"cup","baseAmount":150}"""))
        item.set("amount",json("""{"value":1,"unit":"PIECE"}"""))
        val id = call(u,"createMeal",input).body!!.at("/meal/dishes/0/items/0/id").asString()
        val path = "/v1/diary/items/$id"
        val patch = service.snapshots.obj("version" to 1, "baseUnit" to if (base=="G") "ML" else "G")
        val serving = json("""{"name":"cup","baseAmount":200}""")
        val per100 = json("""{"calories":60}""")
        for (partial in listOf(patch,patch.deepCopy().set("serving",serving),patch.deepCopy().set("nutritionPer100",per100))) {
            assertThat(http(u,"PATCH",path,partial).statusCode()).isEqualTo(400)
        }
        patch.set("serving",serving)
        patch.set("nutritionPer100",per100)
        val result = http(u,"PATCH",path,patch)
        assertThat(result.statusCode()).isEqualTo(200)
        assertThat(json(result.body()).at("/nutrition/calories").asString().toBigDecimal()).isEqualByComparingTo("120")
    }

    @Test fun pieceServingCannotSurviveIntermediateUnitSwitch() {
        val u = user()
        val food = meal()
        val item = food.at("/dishes/0/items/0") as ObjectNode
        item.set("serving",json("""{"name":"cup","baseAmount":150}"""))
        val id = call(u,"createMeal",food).body!!.at("/meal/dishes/0/items/0/id").asString()
        val patch = json("""{"version":1,"baseUnit":"ML","amount":{"value":100,"unit":"ML"}}""")
        assertThat(http(u,"PATCH","/v1/diary/items/$id",patch).statusCode()).isEqualTo(400)
    }

    @Test fun offInputRequiresCatalogDigits() {
        val u = user()
        val input = meal()
        val source = input.at("/dishes/0/items/0/source") as ObjectNode
        source.put("type","OPEN_FOOD_FACTS")
        for (bad in listOf("1a","１２","1 ","0".repeat(33))) {
            source.put("barcode",bad)
            assertThat(http(u,"POST","/v1/diary/meals",input).statusCode()).isEqualTo(400)
            assertThat(http(u,"POST","/v1/saved-dishes",input.at("/dishes/0")).statusCode()).isEqualTo(400)
        }
        assertThat(events(u)).isEmpty()
        source.put("barcode","000123")
        val created = call(u,"createMeal",input).body!!
        assertThat(created.at("/meal/dishes/0/items/0/source/barcode").asString()).isEqualTo("000123")
    }

    @Test fun existingOffSourcesSurviveReadEditConsumeAndExactReplay() {
        val u = user()
        val input = meal() as ObjectNode
        val source = input.at("/dishes/0/items/0/source") as ObjectNode
        source.put("type","OPEN_FOOD_FACTS").put("barcode","123")
        val created = call(u,"createMeal",input).body!!
        val savedId = call(u,"createSavedDish",input.at("/dishes/0")).body!!.path("id").asString()
        // V003 allowed any nonblank barcode. Seed its document and canonical request hash.
        source.put("barcode","OLD")
        val canonical = """{"clientGeneratedId":"${input.path("clientGeneratedId").asString()}","dishes":[{"items":[{"amount":{"unit":"G","value":1.5E+2},"baseUnit":"G","name":"Food","nutritionPer100":{"calories":1E+2,"proteinG":1E+1},"source":{"barcode":"OLD","type":"OPEN_FOOD_FACTS"}}],"name":"Lunch"}],"eatenAt":"2026-10-21T12:00:00Z","localDate":"2026-10-21","timezone":"Europe/Moscow"}"""
        service.jdbc.update("""UPDATE meals SET document=jsonb_set(document,'{dishes,0,items,0,source,barcode}','"OLD"'),
            request_hash=encode(sha256(convert_to(?, 'UTF8')), 'hex') WHERE user_id=?""",canonical,u)
        service.jdbc.update("""UPDATE saved_dishes SET document=jsonb_set(document,'{items,0,source,barcode}','"OLD"')
            WHERE user_id=?""",u)
        assertThat(http(u,"POST","/v1/diary/meals",input).statusCode()).isEqualTo(200)
        assertThat(events(u)).hasSize(2)
        val iid = created.at("/meal/dishes/0/items/0/id").asString()
        val updated = call(u,"updateFoodEntry",json("""{"version":1,"name":"Edited"}"""),"itemId" to iid)
        assertThat(updated.body!!.at("/source/barcode").asString()).isEqualTo("OLD")
        input.remove("dishes")
        input.put("clientGeneratedId",UUID.randomUUID().toString())
        val copy = call(u,"consumeSavedDish",input,"savedDishId" to savedId).body!!
        assertThat(copy.at("/dishes/0/items/0/source/barcode").asString()).isEqualTo("OLD")
    }

    @Test fun receiptAndMealRollbackTogether() {
        val u = user()
        val dish = call(u,"createMeal",meal()).body!!.at("/meal/dishes/0/id").asString()
        val key = UUID.randomUUID()
        fun add() = call(u,"addFoodEntry",meal().at("/dishes/0/items/0"),"dishId" to dish,"idempotencyKey" to key)
        service.tx.executeWithoutResult { status ->
            assertThat(add().status).isEqualTo(201)
            assertThat(count(u,"creation_receipts")).isOne()
            status.setRollbackOnly()
        }
        assertThat(count(u,"creation_receipts")).isZero()
        assertThat(count(u,"progress_source_facts")).isOne()
        assertThat(events(u)).hasSize(2)
        assertThat(add().status).isEqualTo(201)
        assertThat(add().status).isEqualTo(200)
    }

    @Test fun mobileCommandsKeepIntentAndSeenVersion() = kotlinx.coroutines.runBlocking<Unit> {
        val u = user()
        val engine = io.ktor.client.engine.cio.CIO.create()
        try {
            val client = FoodCommands("http://127.0.0.1:$port/v1",engine,token(u))
            val input = foodCommandJson.decodeFromString(SavedDishInput.serializer(),meal().at("/dishes/0").toString())
            val save = SaveDish(input)
            val shown = client.save(save).body()
            assertThat(client.save(foodCommandJson.decodeFromString<SaveDish>(foodCommandJson.encodeToString(save))).status).isEqualTo(200)
            fun consume() = ConsumeDish(shown,kotlinx.datetime.LocalDate.parse("2026-10-21"),
                kotlin.time.Instant.parse("2026-10-21T12:00:00Z"),"UTC")
            val command = consume()
            val future = ConsumeDish(shown,kotlinx.datetime.LocalDate.parse("2026-10-21"),
                kotlin.time.Instant.parse("2026-10-21T20:01:00Z"),"UTC")
            suspend fun denied(command: ConsumeDish, reason: FoodProblem) {
                try {
                    client.consume(command)
                    fail("Unexpected successful meal")
                } catch (e: FoodConfirmationFailure) {
                    assertThat(e.problem).isEqualTo(reason)
                }
            }
            denied(future,FoodProblem.FOOD_IN_FUTURE)
            calendar.failed = true
            denied(command,FoodProblem.CALENDAR_UNAVAILABLE)
            calendar.failed = false
            val recorded = client.consume(command).body()
            val add = AddEntry(recorded.dishes.first().id,input.items.first())
            assertThat(client.addEntry(add).status).isEqualTo(201)
            assertThat(client.addEntry(add).status).isEqualTo(200)
            calendar.set("2026-10-23T04:00:00Z")
            denied(consume(),FoodProblem.DIARY_CLOSED)
            assertThat(client.consume(command).status).isEqualTo(200)
            calendar.reset()
            call(u,"updateSavedDish",json("""{"version":1,"name":"Other"}"""),"savedDishId" to shown.id)
            assertThat(client.consume(command).status).isEqualTo(200)
            try {
                client.consume(consume())
                fail("A new intent must check the version the user saw")
            } catch (e: FoodConfirmationFailure) {
                assertThat(e.problem).isEqualTo(FoodProblem.SAVED_CONFLICT)
            }
            call(u,"deleteSavedDish",null,"savedDishId" to shown.id,"ifMatchVersion" to 2)
            try {
                client.save(save)
                fail("A retry must not restore a deleted template")
            } catch (e: FoodConfirmationFailure) {
                assertThat(e.problem).isEqualTo(FoodProblem.SAVED_CONFLICT)
            }
        } finally { engine.close() }
    }

    @Test fun recentUuidCaseAndLegacyCarbs() {
        val user = user()
        val template = meal()
        (template.at("/dishes/0/items/0/nutritionPer100") as ObjectNode).put("carbsG", 12)
        val item = template.path("dishes")[0].path("items")[0].toString()
        val id = "01900000-0000-7000-8000-abcdefabcdef"
        fun custom(value: String) = item.replace("\"MANUAL\"", "\"CUSTOM\",\"id\":\"$value\"")
        val body = json(template.toString().replace(item, custom(id) + "," + custom(id.uppercase())))
        val meal = call(user,"createMeal",body).body!!.path("meal")
        val mealId = UUID.fromString(meal.path("id").asString())
        service.jdbc.update("UPDATE meals SET document = document #- '{dishes,0,items,1,canonicalCarbs}' WHERE id=?", mealId)
        val items = json(http(user,"GET","/v1/diary/recent-foods").body()).path("items")
        assertThat(items.size()).isOne()
        assertThat(items[0].path("source").path("id").asString()).isEqualTo(id)
        assertThat(items[0].path("nutritionPer100").path("carbsG").isNull).isTrue()
        assertThat(items[0].path("nutrition").path("carbsG").isNull).isTrue()

        val dish = json(http(user, "GET", "/v1/diary/days/2026-10-21").body()).at("/meals/0/dishes/0")
        assertThat(dish.at("/items/0/nutrition/carbsG").asString().toBigDecimal()).isEqualByComparingTo("18")
        assertThat(dish.at("/items/1/nutrition/carbsG").isNull).isTrue()
        assertThat(dish.at("/nutrition/carbsG").isNull).isTrue()
    }

    @Test fun recentDayAndCreateReplayAgreeOnCarbohydrates() {
        val u = user()
        val input = meal()
        (input.at("/dishes/0/items/0/nutritionPer100") as ObjectNode).put("carbsG", 12)
        val created = http(u, "POST", "/v1/diary/meals", input)
        assertThat(created.statusCode()).isEqualTo(201)
        val id = UUID.fromString(json(created.body()).at("/meal/id").asString())
        val initialEvents = events(u).size
        fun verify(legacy: Boolean) {
            val recent = json(http(u, "GET", "/v1/diary/recent-foods").body()).at("/items/0")
            val day = json(http(u, "GET", "/v1/diary/days/2026-10-21").body())
            val repeat = http(u, "POST", "/v1/diary/meals", input)
            assertThat(repeat.statusCode()).isEqualTo(200)
            val replay = json(repeat.body())
            val meals = listOf(day.at("/meals/0"), replay.path("meal"))
            val items = listOf(recent) + meals.map { it.at("/dishes/0/items/0") }
            val values = items.map { it.at("/nutritionPer100/carbsG") }
            val totals = items.map { it.path("nutrition") } + meals.map { it.at("/dishes/0/nutrition") } +
                meals.map { it.path("nutrition") } + listOf(day.path("total"), replay.path("dayTotals"))
            if (legacy) {
                assertThat(values).describedAs("recent, day, replay").allMatch { it.isNull }
                assertThat(totals.all { it.path("carbsG").isNull }).isTrue()
            } else {
                values.forEach { assertThat(it.asString().toBigDecimal()).isEqualByComparingTo("12") }
                totals.forEach { assertThat(it.path("carbsG").asString().toBigDecimal()).isEqualByComparingTo("18") }
            }
            totals.forEach { assertThat(it.path("calories").asString().toBigDecimal()).isEqualByComparingTo("150") }
            meals.forEach { assertThat(it.path("id").asString()).isEqualTo(id.toString()) }
            assertThat(events(u).size).isEqualTo(initialEvents)
        }
        verify(legacy = false)
        assertThat(service.jdbc.update(
            "UPDATE meals SET document = document #- '{dishes,0,items,0,canonicalCarbs}' WHERE id=?", id
        )).isOne()
        verify(legacy = true)
    }

    @Test fun savedDishReadsAlsoRespectTheCarbohydrateMarker() {
        val u = user()
        val dish = meal().at("/dishes/0")
        (dish.at("/items/0/nutritionPer100") as ObjectNode).put("carbsG", 12)
        val path = "/v1/saved-dishes"
        val id = UUID.fromString(json(http(u, "POST", path, dish).body()).path("id").asString())
        assertThat(service.jdbc.update(
            "UPDATE saved_dishes SET document = document #- '{items,0,canonicalCarbs}' WHERE id=?", id
        )).isOne()
        val single = json(http(u, "GET", "$path/$id").body())
        val listed = json(http(u, "GET", "$path?limit=1").body()).at("/items/0")
        for (result in listOf(single, listed)) {
            assertThat(result.at("/items/0/nutritionPer100/carbsG").isNull).isTrue()
            assertThat(result.at("/items/0/nutrition/carbsG").isNull).isTrue()
        }
    }

    @Test fun sameInstantUsesMealIdAndLimitsDistinctProducts() {
        val u = user()
        val byId = mutableMapOf<String,String>()
        for (code in listOf("1","2","3")) {
            val template = meal()
            val item = template.path("dishes")[0].path("items")[0].toString()
            val off = item.replace("\"MANUAL\"", "\"OPEN_FOOD_FACTS\",\"barcode\":\"$code\"")
            val body = json(template.toString().replace(item, "$off,$off"))
            val id = call(u,"createMeal",body).body!!.path("meal").path("id").asString()
            byId[id] = code
        }
        val expected = byId.toSortedMap().values.take(2)
        repeat(2) {
            val items = call(u,"getRecentFoods",null,"limit" to 2).body!!.path("items")
            assertThat(items.toList().map { it.path("source").path("barcode").asString() }).isEqualTo(expected)
        }
    }

    @Test fun equivalentOffRecent() {
        for ((first, last) in listOf("034000470693" to "0034000470693","0034000470693" to "034000470693")) {
            val u = user()
            val original = meal()
            val item = original.path("dishes")[0].path("items")[0].toString()
            fun off(code: String) = item.replace("\"MANUAL\"", "\"OPEN_FOOD_FACTS\",\"barcode\":\"$code\"")
            val input = json(original.toString().replace(item,
                off("0034000470694") + "," + off(first) + "," + off(last).replace("150", "100")))
            assertThat(http(u, "POST", "/v1/diary/meals", input).statusCode()).isEqualTo(201)
            val items = json(http(u, "GET", "/v1/diary/recent-foods").body()).path("items")
            assertThat(items.size()).isEqualTo(2)
            assertThat(items[0].path("previousAmount").path("value").asInt()).isEqualTo(100)
            assertThat(items[0].path("source").path("barcode").asString()).isEqualTo(last)
        }
    }

    @Test fun lastOffPortion() {
        val u = user()
        val food = meal().path("dishes")[0].path("items")[0].toString()
            .replace("\"MANUAL\"", "\"OPEN_FOOD_FACTS\",\"barcode\":\"0000000000001\"")
        val original = meal()
        val input = json(original.toString().replace(original.path("dishes")[0].path("items")[0].toString(),
            food + "," + food.replace("150", "100")))
        assertThat(http(u, "POST", "/v1/diary/meals", input).statusCode()).isEqualTo(201)
        val items = json(http(u, "GET", "/v1/diary/recent-foods").body()).path("items")
        assertThat(items[0].path("previousAmount").path("value").asInt()).isEqualTo(100)
        assertThat(items.size()).isOne()
        assertThat(items[0].path("nutrition").path("calories").asString().toBigDecimal()).isEqualByComparingTo("100")
        assertThat(items[0].path("nutritionPer100").path("fiberG").isNull).isTrue()
        val second = meal()
        val renamed = json(second.toString().replace("12:00:00Z", "12:00:00.001Z")
            .replace(second.path("dishes")[0].path("items")[0].toString(),
                food.replace("Food","Edited") + "," + food.replace("0000000000001","0000000000002")))
        val added = json(http(u,"POST","/v1/diary/meals",renamed).body()).path("meal")
        fun recentFoods() = json(http(u,"GET","/v1/diary/recent-foods").body()).path("items")
        assertThat(recentFoods().size()).isEqualTo(2)
        assertThat(recentFoods()[1].path("name").asString()).isEqualTo("Edited")
        assertThat(http(u,"DELETE","/v1/diary/meals/" + added.path("id").asString(),version=1).statusCode()).isEqualTo(204)
        assertThat(recentFoods()).isEqualTo(items)
        assertThat(json(http(user(), "GET", "/v1/diary/recent-foods").body()).path("items").size()).isZero()
    }
    private fun confirmation(dish: JsonNode, id: UUID = UUID.randomUUID()) =
        (dish.deepCopy() as ObjectNode).also { it.put("clientGeneratedId", id.toString()) }
    @Test fun dishConfirmationWithPhotosAttachesOnceAndRejectsChangedIds() {
        val owner = user()
        val input = meal()
        val mid = call(owner, "createMeal", input).body!!.path("meal").path("id").asString()
        val args = mapOf("mealId" to mid)
        val command = confirmation(input.path("dishes")[0])
        val photo = UUID.randomUUID()
        command.putArray("mediaIds").add(photo.toString())

        // An unavailable Media check must not consume the key or commit any changes.
        failure(503) { service.execute(owner, "addDishToMeal", args, command) }
        assertThat(count(owner, "meal_dish_confirmations")).isZero()
        assertThat(events(owner)).hasSize(2)

        val checks = mutableListOf<Boolean>()
        val resolver = MediaResolver { request ->
            assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse()
            assertThat(request.purpose).isEqualTo(Purpose.DISH_PHOTO)
            assertThat(request.mediaIds).containsExactly(photo)
            checks.add(request.attach)
            listOf(ResolvedMedia(photo, "https://photo.test/full", "https://photo.test/thumb"))
        }
        fun submit(body: JsonNode) = service.execute(owner, "addDishToMeal", args, body, resolver = resolver)
        val created = submit(command)
        assertThat(created.status).isEqualTo(201)
        assertThat(created.body!!.path("photos").size()).isOne()
        val replay = submit(command)
        assertThat(replay.status).isEqualTo(200)
        // JSONB can return an integer for a whole decimal (100 vs 1E+2).
        val current = requireNotNull(replay.body)
        for (field in listOf("id", "mealId", "name", "mediaIds", "photos")) {
            assertThat(current.path(field)).isEqualTo(created.body.path(field))
        }
        assertThat(current.path("version").asLong()).isEqualTo(created.body.path("version").asLong())
        assertThat(current.path("items").single().path("id")).isEqualTo(created.body.path("items").single().path("id"))
        assertThat(current.path("nutrition").path("calories").decimalValue())
            .isEqualByComparingTo(created.body.path("nutrition").path("calories").decimalValue())
        val changed = command.deepCopy().also { it.putArray("mediaIds").add(UUID.randomUUID().toString()) }
        failure(409) { submit(changed) }
        assertThat(checks).containsExactly(true, false)
        val unavailable = service.execute(owner, "addDishToMeal", args, command)
        assertThat(unavailable.status).isEqualTo(200)
        assertThat(unavailable.body!!.path("mediaIds")).isEqualTo(command.path("mediaIds"))
        assertThat(unavailable.body.path("photos").isEmpty).isTrue()
        assertThat(count(owner, "meal_dish_confirmations")).isOne()
        val emitted = events(owner)
        assertThat(emitted).hasSize(5)
        val attachment = emitted.single { it.path("event_type").asString() == "nutrition.media.attached" }
        assertThat(attachment.path("payload").path("mediaIds")).isEqualTo(command.path("mediaIds"))
        assertThat(emitted.toString()).doesNotContain("photo.test")
    }

    @Test fun retryDishConfirmation() {
        val u = user()
        val id = json(http(u, "POST", "/v1/diary/meals", meal()).body()).path("meal").path("id").asString()
        val path = "/v1/diary/meals/$id/dishes"
        val body = confirmation(meal().path("dishes")[0])
        val first = http(u, "POST", path, body)
        assertThat(first.statusCode()).isEqualTo(201)
        val before = events(u).size
        val retry = http(u, "POST", path, body)
        assertThat(retry.statusCode()).isEqualTo(200)
        assertThat(json(retry.body()).path("id")).isEqualTo(json(first.body()).path("id"))
        assertThat(events(u).size).isEqualTo(before)
    }
    @Test fun concurrentDishConfirmationsAreAtomic() {
        val u = user()
        val mid = call(u,"createMeal",meal()).body!!.path("meal").path("id").asString()
        val path = "/v1/diary/meals/$mid/dishes"
        val body = confirmation(meal().path("dishes")[0])
        val start = CyclicBarrier(3)
        val responses = Executors.newFixedThreadPool(3).use { pool ->
            List(3) { pool.submit<HttpResponse<String>> { start.await(); http(u,"POST",path,body) } }.map { it.get() }
        }
        assertThat(responses.map { it.statusCode() }.sorted()).containsExactly(200,200,201)
        val id = json(responses.first().body()).path("id").asString()
        assertThat(responses.map { json(it.body()).path("id").asString() }.distinct()).containsExactly(id)
        assertThat(count(u,"meal_dish_confirmations")).isOne()
        assertThat(count(u,"progress_source_facts")).isEqualTo(2)
        assertThat(count(u,"progress_commit_markers")).isEqualTo(2)
        assertThat(events(u).map { it.path("event_type").asString() }).containsExactlyInAnyOrder(
            "nutrition.meal.created","nutrition.meal.updated","nutrition.day.changed","nutrition.day.changed")
        assertThat(http(u,"POST",path,json(body.toString().replace("\"value\":150","\"value\":150.000000"))).statusCode()).isEqualTo(200)
        assertThat(http(user(),"POST",path,body).statusCode()).isEqualTo(404)
        assertThat(http(u,"POST",path,json(body.toString().replace("Lunch","New"))).statusCode()).isEqualTo(409)
        val invalid = confirmation(body)
        (invalid.path("items") as tools.jackson.databind.node.ArrayNode).add(json("{}"))
        assertThat(http(u,"POST",path,invalid).statusCode()).isEqualTo(400)
        assertThat(events(u)).hasSize(4)
        assertThat(count(u,"meal_dish_confirmations")).isOne()
        val dish = "/v1/diary/dishes/$id"
        assertThat(http(u,"PATCH",dish,json("""{"version":1,"name":"Edited"}""")).statusCode()).isEqualTo(200)
        assertThat(json(http(u,"POST",path,body).body()).path("name").asString()).isEqualTo("Edited")
        assertThat(http(u,"DELETE",dish,version=2).statusCode()).isEqualTo(204)
        assertThat(http(u,"POST",path,body).statusCode()).isEqualTo(409)
        val newer = confirmation(body)
        assertThat(http(u,"POST",path,newer).statusCode()).isEqualTo(201)
        assertThat(http(u,"DELETE","/v1/diary/meals/$mid",version=5).statusCode()).isEqualTo(204)
        assertThat(http(u,"POST",path,newer).statusCode()).isEqualTo(409)
    }

    @Test fun replayAtFiftyAndNamespaceIsolation() {
        val u = user()
        val dish = meal().path("dishes")[0]
        fun create(size: Int): String {
            val input = meal() as ObjectNode
            input.set("dishes",mapper.valueToTree(List(size) { dish }))
            return call(u,"createMeal",input).body!!.path("meal").path("id").asString()
        }
        val first = create(49)
        val second = create(1)
        val command = confirmation(dish)
        fun add(id: String, body: JsonNode = command) = call(u,"addDishToMeal",body,"mealId" to id).status
        assertThat(add(first)).isEqualTo(201)
        assertThat(add(first)).isEqualTo(200)
        failure(400) { add(first, confirmation(dish)) }
        assertThat(add(second)).isEqualTo(201)
        assertThat(count(u,"meal_dish_confirmations")).isEqualTo(2)
        assertThat(call(u,"getRecentFoods",null,"limit" to 1).body!!.path("items").size()).isOne()
    }

    @Test fun foodTimeRejectsFutureAndClosedDateBeforeWriting() {
        val u = user()
        fun add(day: String) = http(u,"POST","/v1/diary/meals",(meal() as ObjectNode)
            .put("localDate",day).put("timezone","UTC").put("eatenAt",day+"T12:00:00Z")).statusCode()
        assertThat(listOf(add("2099-10-21"),add("2000-10-19"))).containsExactly(400,409)
        assertThat(count(u,"meals")).isZero()
        assertThat(count(u,"progress_source_facts")).isZero()
        assertThat(events(u)).isEmpty()
    }

    @Test fun foodTimeChecksServerInstantAcrossSourcesAndMoves() {
        val u = user()
        val path = "/v1/diary/meals"
        val late = (meal() as ObjectNode).put("eatenAt","2026-10-21T16:00:00.000001-04:00")
        val dish = late.at("/dishes/0")
        val saved = call(u,"createSavedDish",dish).body!!.path("id").asString()
        val consume = late.deepCopy().also { it.remove("dishes") }
        val source = providers.source(plan=true,completed=false)
        val command = confirm(source,preview(u,source)).put("localDate","2026-10-21")
            .put("eatenAt","2026-10-21T20:01:00Z")
        val reads = providers.calls.size
        assertThat(http(u,"POST",path,late).statusCode()).isEqualTo(400)
        assertThat(http(u,"POST","/v1/saved-dishes/$saved/consume",consume).statusCode()).isEqualTo(400)
        assertThat(addRecipe(u,command,400).path("code").asString()).isEqualTo("FOOD_IN_FUTURE")
        assertThat(providers.calls).hasSize(reads)
        assertThat(events(u)).isEmpty()
        val now = late.put("eatenAt","2026-10-21T20:00:00Z")
        val created = json(http(u,"POST",path,now).body()).path("meal")
        val resource = path + "/" + created.path("id").asString()
        fun move(day: String, at: String) = http(u,"PATCH",resource,
            service.snapshots.obj("version" to 1,"localDate" to day,"eatenAt" to at)).statusCode()
        assertThat(move("2026-10-21","2026-10-21T20:00:01Z")).isEqualTo(400)
        assertThat(move("2026-10-19","2026-10-19T20:00:00Z")).isEqualTo(409)
        assertThat(move("2026-10-20","2026-10-21T04:00:00Z")).isEqualTo(400)
        assertThat(events(u)).hasSize(2)
        assertThat(move("2026-10-20","2026-10-21T03:59:59Z")).isEqualTo(200)
        val changed = events(u).filter { it.path("event_type").asString() == "nutrition.day.changed" }
        assertThat(changed).hasSize(3)
        assertThat(changed.all { it.path("event_version").asInt()==3 }).isTrue()
        assertThat(changed.single { it.path("aggregate_version").asInt()==2 }.at("/payload/hasFoodEntries").asBoolean()).isFalse()
        assertThat(changed.single { it.at("/payload/localDate").asString()=="2026-10-20" }.at("/payload/hasFoodEntries").asBoolean()).isTrue()
    }

    @Test fun foodTimeClosedParentRejectsChildrenAndMoveButReplaysWithoutCalendar() {
        val u = user()
        val path = "/v1/diary/meals"
        val request = meal()
        val created = json(http(u,"POST",path,request).body()).path("meal")
        val parent = path + "/" + created.path("id").asString()
        val dish = "/v1/diary/dishes/" + created.at("/dishes/0/id").asString()
        val item = "/v1/diary/items/" + created.at("/dishes/0/items/0/id").asString()
        val input = request.at("/dishes/0/items/0")
        val key = UUID.randomUUID().toString()
        assertThat(http(u,"POST","$dish/items",input,key=key).statusCode()).isEqualTo(201)
        val before = events(u).toSet()
        calendar.set("2026-10-23T04:00:00Z")
        val change = json("""{"version":1,"name":"Edited"}""")
        for (resource in listOf(dish,item)) {
            assertThat(http(u,"PATCH",resource,change).statusCode()).isEqualTo(409)
            assertThat(http(u,"DELETE",resource,version=1).statusCode()).isEqualTo(409)
        }
        val move = json("""{"version":2,"localDate":"2026-10-22","eatenAt":"2026-10-22T12:00:00Z"}""")
        assertThat(http(u,"PATCH",parent,move).statusCode()).isEqualTo(409)
        assertThat(http(u,"DELETE",parent,version=2).statusCode()).isEqualTo(409)
        assertThat(http(u,"POST","$parent/dishes",confirmation(request.at("/dishes/0"))).statusCode()).isEqualTo(409)
        assertThat(http(u,"POST","$dish/items",input,key=UUID.randomUUID().toString()).statusCode()).isEqualTo(409)
        calendar.failed = true
        val calls = calendar.calls.get()
        assertThat(http(u,"POST",path,request).statusCode()).isEqualTo(200)
        assertThat(http(u,"POST","$dish/items",input,key=key).statusCode()).isEqualTo(200)
        assertThat(calendar.calls.get()).isEqualTo(calls)
        assertThat(http(u,"POST",path,meal()).statusCode()).isEqualTo(503)
        assertThat(events(u).toSet()).isEqualTo(before)
        assertThat(count(u,"progress_source_facts")).isEqualTo(2)
    }

    @Test fun foodTimeRecipeClosedOnEmptyNextDay() {
        val u = user()
        val source = providers.source(plan=true,completed=false)
        val request = confirm(source,preview(u,source))
        val created = addRecipe(u,request)
        val before = events(u).toSet()
        val dish = "/v1/diary/dishes/" + created.path("dishId").asString()
        val patch = json("""{"version":1,"consumedAmount":{"value":"2.5","unit":"PIECE"}}""")
        calendar.set("2026-10-22T04:00:00Z")
        assertThat(http(u,"PATCH","$dish/recipe-amount",patch).statusCode()).isEqualTo(409)
        assertThat(http(u,"DELETE",dish,version=1).statusCode()).isEqualTo(409)
        val reads = providers.calls.size
        addRecipe(u,request.deepCopy().put("clientGeneratedId",UUID.randomUUID().toString()),409)
        calendar.failed = true
        addRecipe(u,request,200)
        assertThat(providers.calls).hasSize(reads)
        assertThat(events(u).toSet()).isEqualTo(before)
    }

    @Test fun foodTimeTravelShowsCalendarDatesAndKeepsActualZone() = kotlinx.coroutines.runBlocking<Unit> {
        val u = user()
        val engine = io.ktor.client.engine.cio.CIO.create()
        try {
            val client = FoodCommands("http://127.0.0.1:$port/v1",engine,token(u))
            fun date(d: Int) = kotlinx.datetime.LocalDate.parse("2026-03-$d")
            fun opening(d: Int, at: String, zone: String) = com.cookie.user.client.generated.model.DiaryOpening(
                java.time.LocalDate.parse("2026-03-$d"), java.time.OffsetDateTime.parse(at), zone)
            calendar.open("2026-03-15T12:00:00Z","2026-03-16T10:00:00Z",listOf(
                opening(14,"2026-03-14T11:00:00Z","Pacific/Pago_Pago"),
                opening(16,"2026-03-15T11:00:00Z","Pacific/Kiritimati")))
            val screen = client.day(date(15))
            assertThat(screen.editable).isFalse()
            assertThat(screen.editableDates).containsExactly(date(14),date(16))
            assertThat(screen.editingHint).contains("2026-03-14","2026-03-16")
            assertThat(screen.dateFor(kotlin.time.Instant.parse("2026-03-15T10:59:59Z"))).isEqualTo(date(14))
            assertThat(screen.dateFor(kotlin.time.Instant.parse("2026-03-15T11:00:00Z"))).isEqualTo(date(16))
            assertThat(screen.dateFor(kotlin.time.Instant.parse("2026-03-15T13:00:00Z"))).isNull()
            val request = (meal() as ObjectNode).put("eatenAt","2026-03-15T10:59:59Z")
                .put("timezone","Pacific/Kiritimati").put("localDate","2026-03-16")
            val path = "/v1/diary/meals"
            assertThat(http(u,"POST",path,request).statusCode()).isEqualTo(400)
            assertThat(http(u,"POST",path,request.put("localDate","2026-03-15")).statusCode()).isEqualTo(409)
            assertThat(http(u,"POST",path,request.put("localDate","2026-03-14")).statusCode()).isEqualTo(201)
            val shown = client.day(date(14))
            assertThat(shown.editable).isTrue()
            assertThat(shown.day.meals.single().timezone).isEqualTo("Pacific/Kiritimati")
            calendar.open("2026-03-15T10:00:00Z","2026-03-15T11:00:00Z",listOf(
                opening(13,"2026-03-12T10:00:00Z","Pacific/Kiritimati"),
                opening(14,"2026-03-13T10:00:00Z","Pacific/Kiritimati")),pending=true)
            val pending = client.day(date(14))
            assertThat(pending.editableDates).containsExactly(date(13),date(14))
            assertThat(pending.dateFor(kotlin.time.Instant.parse("2026-03-15T09:00:00Z"))).isEqualTo(date(14))
            calendar.failed = true
            assertThat(json(http(u,"GET","/v1/diary/days/2026-03-14").body()).has("foodEditing")).isFalse()
            val degraded = client.day(date(14))
            assertThat(degraded.day.meals).hasSize(1)
            assertThat(degraded.needsRefresh).isTrue()
            assertThat(degraded.editable).isFalse()
        } finally { engine.close() }
    }

    @Test fun foodTimePhotoReplayWinsAcrossMidnight() {
        val u = user()
        val media = UUID.randomUUID()
        val input = meal()
        (input.at("/dishes/0") as ObjectNode).putArray("mediaIds").add(media.toString())
        val photos = listOf(ResolvedMedia(media, "https://photo.test/full", "https://photo.test/thumb"))
        fun submit(resolver: MediaResolver) = service.execute(u,"createMeal",emptyMap(),input,resolver=resolver)
        val result = submit(MediaResolver {
            assertThat(submit(MediaResolver { photos }).status).isEqualTo(201)
            calendar.set("2026-10-23T04:00:00Z")
            calendar.failed = true
            photos
        })
        assertThat(result.status).isEqualTo(200)
        assertThat(count(u,"meals")).isOne()
        assertThat(count(u,"progress_source_facts")).isOne()
        assertThat(events(u)).hasSize(3)
    }

    @Test fun foodTimeOpeningDuringRecipeLookupClosesPreviousDate() {
        val u = user()
        val source = providers.source(plan=false,completed=false)
        val request = confirm(source,preview(u,source)).put("eatenAt","2026-10-20T01:00:00Z")
        fun opening(day: Int, at: String) = com.cookie.user.client.generated.model.DiaryOpening(
            java.time.LocalDate.parse("2026-10-$day"),java.time.OffsetDateTime.parse(at),"Pacific/Kiritimati")
        calendar.open("2026-10-22T07:00:00Z","2026-10-22T11:00:00Z",listOf(
            opening(20,"2026-10-19T10:00:00Z"),opening(21,"2026-10-20T10:00:00Z")),pending=true)
        providers.onRecipeRead = { calendar.set("2026-10-22T08:00:00Z","UTC") }
        try {
            assertThat(addRecipe(u,request,409).path("code").asString()).isEqualTo("DIARY_DAY_CLOSED")
        } finally { providers.onRecipeRead = null }
        assertThat(events(u)).isEmpty()
        assertThat(count(u,"meals")).isZero()
        assertThat(count(u,"progress_source_facts")).isZero()
    }

    @Test fun foodTimeLegacyChildRemovalUsesStoredDay() {
        val u = user()
        calendar.set("2026-10-21T02:00:00Z","Asia/Tokyo")
        val request = (meal() as ObjectNode).put("timezone","Asia/Tokyo").put("eatenAt","2026-10-21T00:30:00+09:00")
        val id = call(u,"createMeal",request).body!!.at("/meal/dishes/0/items/0/id").asString()
        // Simulate an existing pre-calendar record with a device-based date.
        calendar.reset()
        assertThat(http(u,"DELETE","/v1/diary/items/$id",version=1).statusCode()).isEqualTo(204)
        val day = call(u,"getDiaryDay",null,"date" to "2026-10-21").body!!
        assertThat(day.path("meals").size()).isZero()
        assertThat(events(u).count { it.path("event_type").asString()=="nutrition.meal.deleted" }).isOne()
    }

    @Test fun foodTimeCutAfterCalendarReadRejectsLateMutationButNotReplay() {
        val u = user()
        fun opening(day: Int, at: String) = com.cookie.user.client.generated.model.DiaryOpening(
            java.time.LocalDate.parse("2001-03-$day"),java.time.OffsetDateTime.parse(at),"Pacific/Kiritimati")
        calendar.open("2001-03-15T07:00:00Z","2001-03-15T11:00:00Z",listOf(
            opening(13,"2001-03-12T10:00:00Z"),opening(14,"2001-03-13T10:00:00Z")),pending=true)
        val input = (meal() as ObjectNode).put("localDate","2001-03-13").put("eatenAt","2001-03-13T01:00:00Z")
        val created = call(u,"createMeal",input).body!!.path("meal")
        val id = created.at("/dishes/0/items/0/id").asString()
        val before = events(u).toSet()
        // The profile changed while Nutrition waited for the owner lock.
        // The source cut now includes the last admitted edit to the 13th.
        calendar.afterRead = {
            calendar.afterRead = null
            service.tx.executeWithoutResult {
                service.lockActive(u)
                service.progress.requestCut(u,Instant.parse("2001-03-15T08:00:00Z"))
            }
            calendar.set("2001-03-15T08:00:01Z","UTC")
        }
        fun delete() = call(u,"deleteFoodEntry",null,"itemId" to id,"ifMatchVersion" to 1)
        assertThatThrownBy { delete() }.isInstanceOfSatisfying(NutritionFailure::class.java) {
            assertThat(it.status).isEqualTo(409)
            assertThat(it.code).isEqualTo("DIARY_WINDOW_CHANGED")
        }
        assertThatThrownBy { delete() }.hasMessage("DIARY_DAY_CLOSED")
        assertThat(call(u,"createMeal",input).status).isEqualTo(200)
        assertThat(events(u).toSet()).isEqualTo(before)
        assertThat(count(u,"progress_source_facts")).isOne()
        val current = (meal() as ObjectNode).put("localDate","2001-03-15").put("eatenAt","2001-03-15T08:00:00Z")
        assertThat(call(u,"createMeal",current).status).isEqualTo(201)
    }

    private fun user()=UUID.fromString("01900000-0000-7000-8000-${UUID.randomUUID().toString().takeLast(12)}")
    private fun json(s: String)=mapper.readTree(s)
    private fun meal(client: UUID=UUID.randomUUID())=json("""{"clientGeneratedId":"$client","localDate":"2026-10-21","eatenAt":"2026-10-21T12:00:00Z","timezone":"Europe/Moscow","dishes":[{"name":"Lunch","items":[{"source":{"type":"MANUAL"},"name":"Food","baseUnit":"G","amount":{"value":150,"unit":"G"},"nutritionPer100":{"calories":100,"proteinG":10}}]}]}""")
    private fun water(client: UUID=UUID.randomUUID())=json("""{"clientGeneratedId":"$client","amountMl":250,"consumedAt":"2026-10-21T12:00:00Z","localDate":"2026-10-21","timezone":"Europe/Moscow"}""")
    private fun call(u: UUID,op: String,body: JsonNode?=null,vararg args: Pair<String,Any?>)=service.execute(u,op,mapOf(*args),body)
    private fun count(u: UUID,table: String)=service.jdbc.queryForObject("SELECT count(*) FROM $table WHERE user_id=?",Long::class.java,u)!!
    private fun events(u: UUID): List<JsonNode> = service.jdbc.query("SELECT envelope::text FROM outbox_events WHERE user_id=?",{rs,_ -> mapper.readTree(rs.getString(1))},u)
    private fun failure(status: Int,body: ()->Unit) { assertThatThrownBy(body).isInstanceOfSatisfying(NutritionFailure::class.java) { assertThat(it.status).isEqualTo(status) } }

    @Test fun `media checks are outside transaction and only a committed attachment confirms retention`() {
        val u = user()
        val id = UUID.randomUUID()
        val input = meal()
        (input.path("dishes")[0] as ObjectNode).putArray("mediaIds").add(id.toString())
        val resolver = MediaResolver { batch ->
            assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse()
            assertThat(batch.mediaIds).containsExactly(id)
            batch.mediaIds.map { ResolvedMedia(it, "https://photo.test/full", "https://photo.test/thumb") }
        }
        assertThat(http(u, "POST", "/v1/diary/meals", input).statusCode()).isEqualTo(503)
        failure(400) { service.execute(u, "createMeal", emptyMap(), input, resolver = MediaResolver { emptyList() }) }
        assertThat(count(u, "meals")).isZero()
        assertThat(events(u)).isEmpty()
        val created = service.execute(u, "createMeal", emptyMap(), input, resolver = resolver)
        val dish = created.body!!.path("meal").path("dishes")[0]
        assertThat(dish.path("photos")[0].path("thumbnailUrl").stringValue()).isEqualTo("https://photo.test/thumb")
        val stored = service.jdbc.queryForObject("SELECT document::text FROM meals WHERE user_id=?", String::class.java, u)
        assertThat(stored).contains(id.toString()).doesNotContain("photo.test")
        fun confirmations() = events(u).filter { it.path("event_type").asString() == "nutrition.media.attached" }
        val attached = confirmations().single()
        assertThat(attached.path("aggregate_type").asString()).isEqualTo("media_attachment")
        assertThat(attached.path("aggregate_version").longValue()).isEqualTo(1L)
        assertThat(attached.path("event_version").intValue()).isEqualTo(1)
        UUID.fromString(attached.path("aggregate_id").asString())
        assertThat(attached.path("payload")).isEqualTo(
            json("""{"userId":"$u","purpose":"DISH_PHOTO","mediaIds":["$id"]}"""))
        assertThat(events(u).toString()).doesNotContain("photo.test")
        assertThat(events(u).filterNot { it == attached }.toString()).doesNotContain(id.toString())
        assertThat(count(u, "progress_source_facts")).isEqualTo(1L)
        outbox.publishAvailable()
        val published = natsConnection.connected().jetStreamManagement()
            .getLastMessage("COOKIE_EVENTS", "cookie.events.nutrition.media.attached.v1")
        assertThat(mapper.readTree(published.data)).isEqualTo(attached)
        val replay = http(u, "POST", "/v1/diary/meals", input)
        assertThat(replay.statusCode()).isEqualTo(200)
        assertThat(json(replay.body()).path("meal").path("dishes")[0].path("photos").isEmpty).isTrue()
        val args = mapOf("dishId" to dish.path("id").stringValue())
        val detached = service.execute(u, "updateDish", args, json("""{"version":1,"mediaIds":[]}"""))
        assertThat(detached.body!!.path("mediaIds").isEmpty).isTrue()
        failure(409) {
            service.execute(u, "updateDish", args, json("""{"version":2,"mediaIds":["$id"]}"""),
                resolver = MediaResolver { batch ->
                    service.execute(u, "updateDish", args, json("""{"version":2,"name":"Concurrent"}"""))
                    resolver.resolve(batch)
                })
        }
        assertThat(confirmations()).containsExactly(attached) // no replay, detach or stale-version event
        val saved = input.path("dishes")[0].deepCopy() as ObjectNode
        saved.remove("mediaIds")
        saved.put("mediaId", id.toString())
        val createArgs = mapOf("idempotencyKey" to UUID.randomUUID())
        val template = service.execute(u, "createSavedDish", createArgs, saved, resolver = MediaResolver {
            assertThat(it.purpose).isEqualTo(Purpose.SAVED_DISH_PHOTO)
            assertThat(it.attach).isTrue()
            resolver.resolve(it)
        }).body!!
        assertThat(template.path("media").path("id").stringValue()).isEqualTo(id.toString())
        val retry = service.execute(u, "createSavedDish", createArgs, saved, resolver = MediaResolver {
            assertThat(it.attach).isFalse()
            resolver.resolve(it)
        })
        assertThat(retry.status).isEqualTo(200)
        val updated = service.execute(u, "updateSavedDish", mapOf("savedDishId" to template.path("id").stringValue()),
            json("""{"version":1,"mediaId":null}""")).body!!
        assertThat(updated.hasNonNull("mediaId")).isFalse()
        val savedEvent = confirmations().single { it.path("payload").path("purpose").asString() == "SAVED_DISH_PHOTO" }
        assertThat(savedEvent.path("aggregate_id")).isNotEqualTo(attached.path("aggregate_id"))
        assertThat(confirmations()).hasSize(2)
    }

    @Test fun `a failed second media batch or rolled back commit cannot retain any attachment`() {
        val u = user()
        val input = meal() as ObjectNode
        val ids = List(249) { UUID.randomUUID() }
        val template = input.path("dishes")[0] as ObjectNode
        val dishes = (ids + ids.first()).chunked(5).map { batch ->
            template.deepCopy().also { it.set("mediaIds", mapper.valueToTree(batch)) }
        }
        input.set("dishes", mapper.valueToTree(dishes))
        val sizes = mutableListOf<Int>()
        var failSecondBatch = true
        val resolver = MediaResolver { batch ->
            sizes += batch.mediaIds.size
            if (failSecondBatch && sizes.size == 2) error("Second batch unavailable")
            batch.mediaIds.map { ResolvedMedia(it, "https://photo.test/full", "https://photo.test/thumb") }
        }
        failure(503) { service.execute(u, "createMeal", emptyMap(), input, resolver = resolver) }
        assertThat(sizes).containsExactly(100, 100)
        assertThat(count(u, "meals")).isZero()
        assertThat(events(u)).isEmpty()
        failSecondBatch = false
        val owner = JdbcTemplate(DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password))
        owner.execute("CREATE FUNCTION fail_media_commit() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE EXCEPTION ''reject media confirmation''; END'")
        owner.execute("""CREATE CONSTRAINT TRIGGER reject_media_attachment AFTER INSERT ON outbox_events
            DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.subject='cookie.events.nutrition.media.attached.v1')
            EXECUTE FUNCTION fail_media_commit()""")
        try {
            assertThatThrownBy { service.execute(u, "createMeal", emptyMap(), input, resolver = resolver) }
                .hasStackTraceContaining("reject media confirmation")
        } finally {
            owner.execute("DROP TRIGGER reject_media_attachment ON outbox_events")
            owner.execute("DROP FUNCTION fail_media_commit()")
        }
        assertThat(count(u, "meals")).isZero()
        assertThat(events(u)).isEmpty()
        sizes.clear()
        service.execute(u, "createMeal", emptyMap(), input, resolver = resolver)
        assertThat(sizes).containsExactly(100, 100, 49)
        val event = events(u).single { it.path("event_type").asString() == "nutrition.media.attached" }
        assertThat(event.path("payload").path("mediaIds").toList().map { it.asString() })
            .containsExactlyElementsOf(ids.map(UUID::toString))
    }

    @Test fun `HTTP validates Identity signature isolates owners and uses generated transport`() {
        val u=user();val input=meal()
        val created=http(u,"POST","/v1/diary/meals",input)
        assertThat(created.statusCode()).isEqualTo(201)
        val m=json(created.body()).path("meal");val id=m.path("id").stringValue()
        assertThat(m.path("nutrition").path("calories").stringValue().toBigDecimal()).isEqualByComparingTo("150")
        assertThat(http(user(),"PATCH","/v1/diary/meals/$id",json("""{"version":1,"eatenAt":"2026-10-21T14:00:00Z"}""")).statusCode()).isEqualTo(404)
        assertThat(http(u,"POST","/v1/diary/meals",input).statusCode()).isEqualTo(200)
        assertThat(http(u,"GET","/v1/diary/days/2026-10-21").statusCode()).isEqualTo(200)
        assertThat(http(u,"GET","/v1/diary/days/2026-10-21",token="bad").statusCode()).isEqualTo(401)
        assertThat(http(u,"PATCH","/v1/diary/meals/$id",json("""{"version":1,"eatenAt":null}""")).statusCode()).isEqualTo(400)
        assertThat(http(u,"DELETE","/v1/diary/meals/$id",version=1).statusCode()).isEqualTo(204)
        assertThat(http(u,"POST","/v1/diary/meals",input).statusCode()).isEqualTo(409)
    }
    @Test fun `concurrent exact creates and optimistic child updates are serialized`() {
        val u=user();val input=meal();val barrier=CyclicBarrier(2)
        Executors.newFixedThreadPool(2).use { pool ->
            val results=(1..2).map { pool.submit<NutritionService.Result> { barrier.await();call(u,"createMeal",input) } }.map { it.get(10,TimeUnit.SECONDS) }
            assertThat(results.map { it.status }).containsExactlyInAnyOrder(200,201)
        }
        assertThat(count(u,"meals")).isEqualTo(1);assertThat(count(u,"outbox_events")).isEqualTo(2)
        val m=call(u,"createMeal",input).body!!.path("meal")
        val item=m.path("dishes")[0].path("items")[0];val itemId=item.path("id").stringValue()
        val patch=json("""{"version":1,"amount":{"value":200,"unit":"G"}}""")
        assertThat(call(u,"updateFoodEntry",patch,"itemId" to itemId).body!!.path("nutrition").path("calories").decimalValue()).isEqualByComparingTo("200")
        failure(409) { call(u,"updateFoodEntry",patch,"itemId" to itemId) }
        val after=call(u,"getDiaryDay",null,"date" to "2026-10-21").body!!
        assertThat(after.path("meals")[0].path("version").longValue()).isEqualTo(2)
        failure(404) { call(user(),"deleteFoodEntry",null,"itemId" to itemId,"ifMatchVersion" to 2) }
        val changed=input.deepCopy() as ObjectNode;changed.put("eatenAt","2026-10-21T13:00:00Z")
        failure(409) { call(u,"createMeal",changed) }
    }
    @Test fun `real producer publishes versioned Notification snapshots through PostgreSQL and JetStream`() {
        val u=user();val m=call(u,"createMeal",meal()).body!!.path("meal");val id=m.path("id").stringValue()
        calendar.set("2026-10-22T13:00:00Z")
        call(u,"updateMeal",json("""{"version":1,"eatenAt":"2026-10-22T12:00:00Z","localDate":"2026-10-22"}"""),"mealId" to id)
        call(u,"deleteMeal",null,"mealId" to id,"ifMatchVersion" to 2)
        val w=call(u,"addWaterEntry",water()).body!!;val wid=w.path("id").stringValue()
        call(u,"updateWaterEntry",json("""{"version":1,"consumedAt":"2026-10-22T12:00:00Z","localDate":"2026-10-22"}"""),"waterEntryId" to wid)
        call(u,"deleteWaterEntry",null,"waterEntryId" to wid,"ifMatchVersion" to 2)
        val expected=events(u)
        repeat(10) { outbox.publishAvailable() }
        assertThat(service.jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE user_id=? AND published_at IS NULL",Long::class.java,u)).isZero()
        val management=natsConnection.connected().jetStreamManagement()
        val messages=(1..management.getStreamInfo("COOKIE_EVENTS").streamState.lastSequence).mapNotNull { seq ->
            runCatching { mapper.readTree(management.getMessage("COOKIE_EVENTS",seq).data) }.getOrNull()
        }.filter { it.path("payload").path("userId").asString()==u.toString() }
        assertThat(messages.map { it.path("event_id").stringValue() }.toSet()).isEqualTo(expected.map { it.path("event_id").stringValue() }.toSet())
        messages.forEach { assertNotificationContract(it) }
        val meals=messages.filter { it.path("event_type").stringValue().startsWith("nutrition.meal.") }.sortedBy { it.path("aggregate_version").longValue() }
        assertThat(meals.map { it.path("aggregate_version").longValue() }).containsExactly(1,2,3)
        assertThat(meals.last().path("event_type").stringValue()).isEqualTo("nutrition.meal.deleted")
        val water=messages.filter { it.path("event_type").stringValue()=="nutrition.water.changed" }
        assertThat(water.size).isEqualTo(4)
        assertThat(water.filter { it.path("payload").path("totalMl").longValue()==0L }).hasSize(2)
        water.filter { it.path("payload").path("totalMl").longValue()==0L }.forEach { assertThat(it.path("payload").has("lastConsumedAt")).isTrue();assertThat(it.path("payload").path("lastConsumedAt").isNull).isTrue() }
        // Consumer-style out-of-order folding is contract evidence only, NOT Notification E2E.
        val projection=mutableMapOf<String,JsonNode>()
        (meals.reversed()+meals).forEach { e -> val key=e.path("aggregate_id").stringValue();if((projection[key]?.path("aggregate_version")?.longValue()?:0)<e.path("aggregate_version").longValue()) projection[key]=e }
        assertThat(projection.values.single().path("event_type").stringValue()).isEqualTo("nutrition.meal.deleted")
    }
    @Test fun `cut proves PostgreSQL commit time across midnight and survives WAL redelivery`() {
        val owner = JdbcTemplate(DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password))
        val lost = user()
        call(lost, "createMeal", meal())
        owner.execute("CREATE ROLE nutrition_progress_capture LOGIN PASSWORD 'capture-test'")
        owner.execute("CREATE ROLE nutrition_progress_replication LOGIN REPLICATION PASSWORD 'replication-test'")
        val provision = Path.of("ops/progress-capture.sql").toFile().readLines().filterNot { it.startsWith("\\") }.joinToString("\n")
        // The lost account wrote its marker before capture. Provisioning must not conceal the gap.
        assertThatThrownBy { owner.execute(provision) }.hasStackTraceContaining("Invalid or lost Nutrition slot")
        // Deliberately simulate the historical gap as the test owner for the cut/replay checks below.
        owner.execute("SELECT pg_create_logical_replication_slot('nutrition_progress','pgoutput')")
        owner.execute(provision)
        val capture = JdbcTemplate(DriverManagerDataSource(postgres.jdbcUrl, "nutrition_progress_capture", "capture-test"))
        val u = user()
        val empty = user()
        call(u, "createMeal", meal())
        assertThatThrownBy {
            service.tx.executeWithoutResult {
                call(u, "createMeal", meal())
                error("rollback")
            }
        }.isInstanceOf(IllegalStateException::class.java)
        val boundary = requireNotNull(service.tx.execute {
            val next = service.jdbc.queryForObject(
                "SELECT date_trunc('second', clock_timestamp()) + interval '2 seconds'", OffsetDateTime::class.java,
            )!!
            call(u, "createMeal", meal())
            service.jdbc.query("SELECT pg_sleep_until(?::timestamptz + interval '20 milliseconds')", { _, _ -> Unit }, next)
            next.toInstant()
        })
        for (account in listOf(u, empty, lost)) {
            val request = json("""{
                "event_id":"${UUID.randomUUID()}","event_type":"progress.nutrition_cut.requested",
                "event_version":1,"occurred_at":"${Instant.now()}","producer":"progress",
                "aggregate_type":"progress_source","aggregate_id":"$account","payload":{"userId":"$account","boundary":"$boundary"}
            }""")
            service.handleProgressRequest("cookie.events.progress.nutrition_cut.requested.v1", mapper.writeValueAsBytes(request))
        }
        CommitMarkerReader(postgres.jdbcUrl, "nutrition_progress_replication", "replication-test", "nutrition_progress", "progress_commit_markers").use { reader ->
            val journal = NutritionService(capture, org.springframework.transaction.support.TransactionTemplate(
                org.springframework.jdbc.datasource.DataSourceTransactionManager(checkNotNull(capture.dataSource)),
            ), mapper).progress
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            var simulatedFailure = false
            while (System.nanoTime() < deadline &&
                (count(u, "progress_source_cuts") + count(empty, "progress_source_cuts") < 2 ||
                    owner.queryForObject("SELECT count(*) FROM progress_source_faults WHERE user_id=?", Long::class.java, lost) == 0L)
            ) {
                try {
                    reader.poll {
                        journal.record(it)
                        if (!simulatedFailure) {
                            simulatedFailure = true
                            throw IllegalStateException("test failure between persistence and WAL feedback")
                        }
                    }
                } catch (e: IllegalStateException) {
                    if (e.message != "test failure between persistence and WAL feedback") throw e
                }
                Thread.sleep(30)
            }
        }
        assertThat(count(u, "progress_source_facts")).isEqualTo(2)
        assertThat(count(u, "progress_source_commits")).isEqualTo(2)
        val proof = events(u).single { it.path("event_type").asString() == "nutrition.progress_cut.confirmed" }.path("payload")
        assertThat(proof.path("beforeSeq").longValue()).isEqualTo(1)
        assertThat(proof.path("throughSeq").longValue()).isEqualTo(1)
        val emptyProof = events(empty).single { it.path("event_type").asString() == "nutrition.progress_cut.confirmed" }.path("payload")
        assertThat(emptyProof.path("throughSeq").longValue()).isZero()
        assertThat(count(lost, "progress_source_cuts")).isZero()
        assertThat(owner.queryForObject("SELECT count(*) FROM progress_source_faults WHERE user_id=?", Long::class.java, lost)).isEqualTo(1)
        assertThat(service.jdbc.update("DELETE FROM progress_source_accounts WHERE user_id=?", u)).isZero()
        assertThatThrownBy {
            service.jdbc.update("INSERT INTO progress_source_accounts(user_id,evidence_fault) VALUES (?,false)", user())
        }.isInstanceOf(org.springframework.dao.DataAccessException::class.java)
        outbox.publishAvailable()
        val stream = natsConnection.connected().jetStreamManagement()
        val last = stream.getLastMessage("COOKIE_EVENTS", "cookie.events.nutrition.progress_cut.confirmed.v1")
        assertThat(mapper.readTree(last.data).path("payload").path("boundary").asString()).isEqualTo(boundary.toString())
        val original = events(u).single { it.path("payload").path("sourceSeq").asLong(0) == 2L }
        val brokerFact = stream.getLastMessage("COOKIE_EVENTS", "cookie.events.nutrition.day.changed.v3")
        assertThat(mapper.readTree(brokerFact.data)).isEqualTo(original)
        stream.deleteMessage("COOKIE_EVENTS", brokerFact.seq)
        val replay = json("""{
            "event_id":"${UUID.randomUUID()}","event_type":"progress.nutrition_replay.requested",
            "event_version":1,"occurred_at":"${Instant.now()}","producer":"progress",
            "aggregate_type":"progress_source","aggregate_id":"$u","payload":{"userId":"$u","firstSeq":2,"lastSeq":2}
        }""")
        service.handleProgressRequest("cookie.events.progress.nutrition_replay.requested.v1", mapper.writeValueAsBytes(replay))
        outbox.publishAvailable()
        val replayed = stream.getLastMessage("COOKIE_EVENTS", "cookie.events.nutrition.progress_fact.replayed.v1")
        assertThat(mapper.readTree(replayed.data).path("payload").path("event")).isEqualTo(original)
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = ["deleteDish", "deleteFoodEntry"])
    fun lastChildDeletionClearsZeroCalorieMeal(operation: String) {
        val u = user()
        val input = meal() as ObjectNode
        val nutrition = input.path("dishes")[0].path("items")[0].path("nutritionPer100") as ObjectNode
        nutrition.put("calories", 0)
        val created = call(u, "createMeal", input).body!!.path("meal")
        val dish = created.path("dishes")[0]
        fun latest() = events(u).filter { it.path("event_type").asString() == "nutrition.day.changed" }
            .maxBy { it.path("aggregate_version").longValue() }.path("payload")

        assertThat(latest().path("hasFoodEntries")).isEqualTo(json("true"))
        assertThat(latest().path("nutritionTotals").path("calories").decimalValue()).isEqualByComparingTo("0")
        val target = if (operation == "deleteDish") "dishId" to dish.path("id").asString()
            else "itemId" to dish.path("items")[0].path("id").asString()
        assertThat(call(u, operation, null, target, "ifMatchVersion" to 1).status).isEqualTo(204)
        val empty = latest()
        assertThat(empty.path("mealCount").longValue()).isZero()
        assertThat(empty.at("/nutritionTotals/calories").decimalValue()).isEqualByComparingTo("0")
        assertThat(empty.path("sourceSeq").longValue()).isEqualTo(2L)
        assertThat(call(u,"getDiaryDay",null,"date" to "2026-10-21").body!!.path("meals").size()).isZero()
        failure(404) { call(u,operation,null,target,"ifMatchVersion" to 1) }
        failure(409) { call(u,"createMeal",input) }
        val published = events(u)
        assertThat(published.map { it.path("event_type").asString() }).containsExactlyInAnyOrder(
            "nutrition.meal.created","nutrition.day.changed","nutrition.meal.deleted","nutrition.day.changed")
        val deleted = published.single { it.path("event_type").asString()=="nutrition.meal.deleted" }
        assertThat(deleted.at("/payload/mealId")).isEqualTo(created.path("id"))
        assertThat(deleted.path("aggregate_version").asLong()).isEqualTo(2L)
        assertThat(empty.path("hasFoodEntries")).isEqualTo(json("false"))
        assertThat(empty.path("zoneProvenance").path("state").asString()).isEqualTo("EMPTY")

        val next = meal() as ObjectNode
        next.put("timezone", "UTC")
        call(u, "createMeal", next)
        val logged = latest()
        assertThat(logged.path("mealCount").longValue()).isEqualTo(1)
        assertThat(logged.path("zoneProvenance").path("timezone").asString()).isEqualTo("UTC")
    }

    @Test fun lastChildDeletionPreservesOtherDishesAndMeals() {
        val u = user()
        val input = meal() as ObjectNode
        (input.at("/dishes/0/items/0/nutritionPer100") as ObjectNode).put("calories",0)
        val keep = call(u,"createMeal",input).body!!.path("meal")
        val mealId = keep.path("id").asString()
        val add = confirmation(meal().at("/dishes/0"))
        val dish = call(u,"addDishToMeal",add,"mealId" to mealId).body!!
        val other = call(u,"createMeal",(meal() as ObjectNode).put("timezone","UTC")).body!!.path("meal")
        val item = dish.at("/items/0/id").asString()
        assertThat(http(u,"DELETE","/v1/diary/items/$item",version=1).statusCode()).isEqualTo(204)
        failure(409) { call(u,"addDishToMeal",add,"mealId" to mealId) }
        val current = call(u,"getDiaryDay",null,"date" to "2026-10-21").body!!.path("meals")
            .single { it.path("id").asString()==mealId }
        assertThat(service.hash(current.path("dishes"))).isEqualTo(service.hash(keep.path("dishes")))
        assertThat(current.path("version").asLong()).isEqualTo(3L)
        fun latest() = events(u).filter { it.path("event_type").asString()=="nutrition.day.changed" }
            .maxBy { it.path("aggregate_version").asLong() }.path("payload")
        assertThat(latest().at("/zoneProvenance/state").asString()).isEqualTo("MIXED")
        assertThat(latest().at("/nutritionTotals/calories").decimalValue()).isEqualByComparingTo("150")
        assertThat(events(u).count { it.path("event_type").asString()=="nutrition.meal.updated" }).isEqualTo(2)
        call(u,"deleteDish",null,"dishId" to other.at("/dishes/0/id").asString(),"ifMatchVersion" to 1)
        val left = latest()
        assertThat(left.path("mealCount").asInt()).isOne()
        assertThat(left.path("hasFoodEntries").asBoolean()).isTrue()
        assertThat(left.at("/nutritionTotals/calories").decimalValue()).isEqualByComparingTo("0")
        assertThat(left.at("/zoneProvenance/timezone").asString()).isEqualTo("Europe/Moscow")
    }

    @Test fun lastChildDeletionIgnoresLegacyEmptyMeals() {
        val u = user()
        val legacy = meal()
        val old = call(u,"createMeal",legacy).body!!.path("meal")
        // Recreate the document left by an older writer after removing its only dish.
        val doc = old.deepCopy() as ObjectNode
        doc.set("dishes",mapper.createArrayNode())
        doc.set("nutrition",service.snapshots.total(emptyList()))
        service.jdbc.update("UPDATE meals SET document=?::jsonb WHERE user_id=? AND id=?",
            doc.toString(),u,UUID.fromString(old.path("id").asString()))
        assertThat(call(u,"getDiaryDay",null,"date" to "2026-10-21").body!!.path("meals").size()).isZero()
        failure(409) { call(u,"createMeal",legacy) }
        val real = call(u,"createMeal",meal()).body!!.path("meal")
        call(u,"deleteDish",null,"dishId" to real.at("/dishes/0/id").asString(),"ifMatchVersion" to 1)
        val day = events(u).single { it.path("event_type").asString()=="nutrition.day.changed" &&
            it.path("aggregate_version").asLong()==3L }.path("payload")
        assertThat(day.path("mealCount").asInt()).isZero()
        assertThat(day.path("hasFoodEntries").asBoolean()).isFalse()
        assertThat(day.at("/zoneProvenance/state").asString()).isEqualTo("EMPTY")
        assertThat(planningDay(u,"2026-10-21").total.calories.toBigDecimal()).isEqualByComparingTo("0")
    }

    @Test fun lastChildDeletionCannotReviveLegacyEmptyDish() {
        val u = user()
        val created = call(u,"createMeal",meal()).body!!.path("meal")
        val id = created.path("id").asString()
        val command = confirmation(meal().at("/dishes/0"))
        val dish = call(u,"addDishToMeal",command,"mealId" to id).body!!.deepCopy() as ObjectNode
        dish.set("items",mapper.createArrayNode())
        dish.set("nutrition",service.snapshots.total(emptyList()))
        val doc = created.deepCopy() as ObjectNode
        doc.set("dishes",mapper.createArrayNode().add(dish))
        doc.set("nutrition",service.snapshots.total(emptyList()))
        doc.put("version",2)
        service.jdbc.update("UPDATE meals SET document=?::jsonb WHERE user_id=? AND id=?",
            doc.toString(),u,UUID.fromString(id))
        failure(409) { call(u,"addDishToMeal",command,"mealId" to id) }
        failure(404) { call(u,"updateMeal",json("""{"version":2,"eatenAt":"2026-10-21T14:00:00Z"}"""),"mealId" to id) }
        failure(404) { call(u,"addFoodEntry",meal().at("/dishes/0/items/0"),"dishId" to dish.path("id").asString()) }
        assertThat(events(u)).hasSize(4)
        assertThat(call(u,"deleteMeal",null,"mealId" to id,"ifMatchVersion" to 2).status).isEqualTo(204)
        assertThat(events(u).count { it.path("event_type").asString()=="nutrition.meal.deleted" }).isOne()
    }

    @Test fun lastChildDeletionRacesWithEdit() {
        val u = user()
        val created = call(u,"createMeal",meal()).body!!.path("meal")
        val path = "/v1/diary/items/" + created.at("/dishes/0/items/0/id").asString()
        val patch = json("""{"version":1,"amount":{"value":200,"unit":"G"}}""")
        val barrier = CyclicBarrier(2)
        val (delete,edit) = Executors.newFixedThreadPool(2).use { pool ->
            val deleting = pool.submit<Int> { barrier.await(); http(u,"DELETE",path,version=1).statusCode() }
            val editing = pool.submit<Int> { barrier.await(); http(u,"PATCH",path,patch).statusCode() }
            deleting.get(10,TimeUnit.SECONDS) to editing.get(10,TimeUnit.SECONDS)
        }
        val day = call(u,"getDiaryDay",null,"date" to "2026-10-21").body!!
        if (delete==204) {
            assertThat(edit).isEqualTo(404)
            assertThat(day.path("meals").size()).isZero()
        } else {
            assertThat(delete).isEqualTo(409)
            assertThat(edit).isEqualTo(200)
            assertThat(day.at("/total/calories").decimalValue()).isEqualByComparingTo("200")
        }
        assertThat(count(u,"progress_source_facts")).isEqualTo(2)
        assertThat(events(u)).hasSize(4)
    }

    @Test fun recipeSurvivesLastChildDeletionUntilExplicitRemoval() {
        val u = user()
        val source = providers.source(plan=true,completed=false)
        val command = confirm(source,preview(u,source,"3"))
        val fact = addRecipe(u,command)
        val mealId = fact.path("mealId").asString()
        val dish = call(u,"addDishToMeal",confirmation(meal().at("/dishes/0")),"mealId" to mealId).body!!
        val target = "itemId" to dish.at("/items/0/id").asString()
        call(u,"deleteFoodEntry",null,target,"ifMatchVersion" to 1)
        val retained = call(u,"getDiaryDay",null,"date" to "2026-10-20").body!!.at("/meals/0/dishes")
        assertThat(retained.size()).isOne()
        assertThat(retained[0].at("/recipeFact/dishId")).isEqualTo(fact.path("dishId"))
        assertThat(planningDay(u,"2026-10-20").total.calories.toBigDecimal()).isEqualByComparingTo("300")
        val id = "dishId" to fact.path("dishId").asString()
        fun remove() = call(u,"deleteDish",null,id,"ifMatchVersion" to 1)
        assertThatThrownBy {
            service.tx.executeWithoutResult { remove(); error("rollback") }
        }.isInstanceOf(IllegalStateException::class.java)
        assertThat(events(u)).hasSize(7)
        assertThat(planningDay(u,"2026-10-20").linkedCounts[providers.item.toString()]).isOne()
        assertThat(remove().status).isEqualTo(204)
        failure(404) { remove() }
        addRecipe(u,command,409)
        val all = events(u)
        assertThat(all).hasSize(10)
        val deleted = all.single { it.path("event_type").asString()=="nutrition.meal.deleted" }
        assertThat(deleted.path("aggregate_version").asLong()).isEqualTo(4L)
        val links = all.filter { it.path("event_type").asString()=="nutrition.plan_item_fact.changed" }
        assertThat(links).hasSize(2)
        val revoked = links.single { !it.at("/payload/active").asBoolean() }
        assertThat(revoked.at("/payload/dishId")).isEqualTo(fact.path("dishId"))
        assertThat(revoked.at("/payload/factVersion").asLong()).isEqualTo(2L)
        assertThat(revoked.at("/payload/dayVersion").asLong()).isEqualTo(4L)
        assertThat(planningDay(u,"2026-10-20").linkedCounts).isEmpty()
    }

    private fun assertNotificationContract(e: JsonNode) {
        UUID.fromString(e.path("event_id").stringValue());Instant.parse(e.path("occurred_at").stringValue())
        assertThat(e.path("producer").stringValue()).isEqualTo("nutrition")
        val expectedWireVersion = if (e.path("event_type").asString()=="nutrition.day.changed") 3 else 1
        assertThat(e.path("event_version").intValue()).isEqualTo(expectedWireVersion)
        assertThat(e.path("aggregate_version").longValue()).isPositive()
        val p=e.path("payload");UUID.fromString(p.path("userId").stringValue())
        when(e.path("event_type").stringValue()) {
            "nutrition.meal.created","nutrition.meal.updated" -> { UUID.fromString(p.path("mealId").stringValue());Instant.parse(p.path("eatenAt").stringValue());assertThat(p.has("dishes")).isFalse() }
            "nutrition.meal.deleted" -> UUID.fromString(p.path("mealId").stringValue())
            "nutrition.water.changed" -> { java.time.LocalDate.parse(p.path("localDate").stringValue());assertThat(p.path("totalMl").longValue()).isNotNegative();assertThat(p.has("lastConsumedAt")).isTrue();if(!p.path("lastConsumedAt").isNull) Instant.parse(p.path("lastConsumedAt").stringValue()) }
            "nutrition.day.changed" -> {
                assertThat(p.path("nutritionTotals").isObject).isTrue()
                assertThat(p.path("mealCount").isIntegralNumber).isTrue()
                assertThat(p.path("sourceSeq").longValue()).isPositive()
            }
            else -> fail("Unexpected producer event")
        }
    }
    @Test fun `transaction rollback leaves neither diary nor event and expired claims fence old workers`() {
        val u=user()
        assertThatThrownBy { service.tx.executeWithoutResult { call(u,"createMeal",meal());error("crash before commit") } }.isInstanceOf(IllegalStateException::class.java)
        assertThat(count(u,"meals")).isZero();assertThat(count(u,"outbox_events")).isZero()
        call(u,"createMeal",meal());val first=outbox.claim().filter { mapper.readTree(it.body).path("payload").path("userId").asString()==u.toString() }
        assertThat(first).hasSize(2)
        service.jdbc.update("UPDATE outbox_events SET claimed_until=clock_timestamp()-interval '1 second' WHERE user_id=?",u)
        val second=outbox.claim().filter { it.id in first.map { c -> c.id } }
        assertThat(second).hasSize(2)
        first.forEach { assertThat(outbox.complete(it)).isFalse() }
        second.forEach(outbox::release)
        service.jdbc.update("UPDATE outbox_events SET available_at=clock_timestamp() WHERE user_id=?",u)
        outbox.publishAvailable()
        assertThat(service.jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE user_id=? AND published_at IS NULL",Long::class.java,u)).isZero()
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans=[true,false])
    fun `interrupted batch recovers submitted and untouched claims without duplicate broker messages`(interruptSubmit:Boolean) {
        val u=user();repeat(3) { call(u,"addWaterEntry",water()) }
        val claims=outbox.claim();assertThat(claims).hasSize(3)
        val actual=natsConnection.jetStream()
        val accepted=mutableMapOf<UUID,Long>()
        var submitted=0
        val stream=org.mockito.Mockito.mock(io.nats.client.JetStream::class.java) { invocation ->
            if(invocation.method.name!="publishAsync") org.mockito.Mockito.RETURNS_DEFAULTS.answer(invocation)
            else {
                val index=submitted++
                if(interruptSubmit && index==1) throw InterruptedException("interrupt second submission")
                val ack=actual.publishAsync(invocation.getArgument<String>(0),invocation.getArgument<io.nats.client.impl.Headers>(1),invocation.getArgument<ByteArray>(2)).get(5,TimeUnit.SECONDS)
                accepted[claims[index].id]=ack.seqno
                if(!interruptSubmit && index==1) object : java.util.concurrent.CompletableFuture<io.nats.client.api.PublishAck>() {
                    override fun get(timeout:Long,unit:TimeUnit):io.nats.client.api.PublishAck = throw InterruptedException("interrupt second ACK wait")
                } else java.util.concurrent.CompletableFuture.completedFuture(ack)
            }
        }
        val connection=org.mockito.Mockito.mock(NatsJetStreamConnection::class.java)
        org.mockito.Mockito.`when`(connection.jetStream()).thenReturn(stream)
        val publisher=org.mockito.Mockito.spy(NutritionOutbox(service.jdbc,connection,SimpleMeterRegistry()))
        org.mockito.Mockito.doReturn(claims).`when`(publisher).claim()
        try {
            publisher.publishAvailable()
            assertThat(Thread.currentThread().isInterrupted).isTrue()
        } finally { Thread.interrupted() }
        assertThat(submitted).isEqualTo(if(interruptSubmit) 2 else 3)
        assertThat(service.jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE user_id=? AND published_at IS NOT NULL",Long::class.java,u)).isEqualTo(if(interruptSubmit) 0L else 1L)
        // Advance durable lease/retry eligibility without sleeping or changing production timeouts.
        service.jdbc.update("UPDATE outbox_events SET claimed_until=clock_timestamp()-interval '1 second' WHERE user_id=? AND claim_id IS NOT NULL",u)
        service.jdbc.update("UPDATE outbox_events SET available_at=clock_timestamp() WHERE user_id=? AND published_at IS NULL",u)
        outbox.publishAvailable()
        assertThat(service.jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE user_id=? AND published_at IS NOT NULL",Long::class.java,u)).isEqualTo(3)
        for(c in claims) {
            assertThat(outbox.complete(c)).isFalse()
            val duplicate=actual.publish(c.subject,io.nats.client.impl.Headers().add("Nats-Msg-Id",c.id.toString()),c.body.toByteArray())
            assertThat(duplicate.isDuplicate).isTrue()
            accepted[c.id]?.let { assertThat(duplicate.seqno).isEqualTo(it) }
        }
    }

    @Test fun `saved dish consumption copies snapshots and retries do not duplicate`() {
        val u=user();val original=meal().path("dishes")[0]
        val saved=call(u,"createSavedDish",original).body!!;val sid=saved.path("id").stringValue()
        val input=meal().deepCopy() as ObjectNode;input.remove("dishes")
        val consumed=call(u,"consumeSavedDish",input,"savedDishId" to sid).body!!
        assertThat(call(u,"consumeSavedDish",input,"savedDishId" to sid).status).isEqualTo(200)
        call(u,"updateSavedDish",json("""{"version":1,"name":"Different"}"""),"savedDishId" to sid)
        assertThat(consumed.path("dishes")[0].path("name").stringValue()).isEqualTo("Lunch")
        assertThat(consumed.path("dishes")[0].path("items")[0].path("id")).isNotEqualTo(saved.path("items")[0].path("id"))
        assertThat(count(u,"meals")).isEqualTo(1)
    }
    @Test fun `deletion consumes Identity-shaped envelope via JetStream and rejects stale JWT writes`() {
        val u=user()
        val mealId=call(u,"createMeal",meal()).body!!.path("meal").path("id").asString()
        call(u,"addDishToMeal",confirmation(meal().path("dishes")[0]),"mealId" to mealId)
        call(u,"addWaterEntry",water())
        call(u,"createSavedDish",meal().at("/dishes/0"),"idempotencyKey" to UUID.randomUUID())
        assertThat(count(u,"creation_receipts")).isOne()
        val event=service.snapshots.obj("event_id" to UUID.randomUUID(),"event_type" to "account.deletion.requested","event_version" to 1,"producer" to "identity","occurred_at" to Instant.now(),"aggregate_type" to "account","aggregate_id" to u,
            "payload" to mapOf("accountId" to u,"deletionRequestId" to UUID.randomUUID(),"requestedAt" to Instant.now()))
        natsConnection.jetStream().publish(DeletionConsumer.SUBJECT,mapper.writeValueAsBytes(event))
        repeat(10) { consumer.poll() }
        deletion.handle(DeletionConsumer.SUBJECT,mapper.writeValueAsBytes(event))
        assertThat(count(u,"meal_dish_confirmations")).isZero()
        assertThat(count(u,"creation_receipts")).isZero()
        assertThat(count(u,"meals")).isZero();assertThat(count(u,"water_entries")).isZero();assertThat(count(u,"outbox_events")).isZero()
        assertThat(count(u,"account_tombstones")).isEqualTo(1)
        failure(403) { call(u,"createMeal",meal()) }
        assertThat(http(u,"GET","/v1/diary/days/2026-10-21").statusCode()).isEqualTo(403)
        assertThatThrownBy { service.jdbc.update("DELETE FROM account_tombstones WHERE user_id=?",u) }.isInstanceOf(org.springframework.dao.DataAccessException::class.java)
        assertThatThrownBy { service.jdbc.update("UPDATE account_tombstones SET deleted_at=clock_timestamp() WHERE user_id=?",u) }.isInstanceOf(org.springframework.dao.DataAccessException::class.java)
        assertThatThrownBy { service.jdbc.queryForList("SELECT * FROM flyway_schema_history") }.isInstanceOf(org.springframework.dao.DataAccessException::class.java)
    }
    @Test fun `invalid numeric units and dates do not mutate persisted state`() {
        val u=user()
        for(input in listOf(meal().toString().replace("\"value\":150","\"value\":-1"),meal().toString().replace("\"unit\":\"G\"","\"unit\":\"ML\""),meal().toString().replace("2026-10-21T12:00:00Z","2026-10-22T12:00:00Z"))) failure(400) { call(u,"createMeal",json(input)) }
        assertThat(count(u,"meals")).isZero();assertThat(count(u,"outbox_events")).isZero()
    }
    @Test fun `recent foods chooses the later fractional instant`() {
        val u=user()
        call(u,"createMeal",meal())
        val later=meal().toString().replace("12:00:00Z","12:00:00.500Z").replace("\"value\":150","\"value\":200")
        call(u,"createMeal",json(later))
        val recent=call(u,"getRecentFoods",null,"limit" to 20).body!!.path("items")[0]
        assertThat(recent.path("previousAmount").path("value").intValue()).isEqualTo(200)
    }
    @Test fun `overflow event version cannot delete data`() {
        val u=user();call(u,"createMeal",meal())
        val event=service.snapshots.obj("event_id" to UUID.randomUUID(),"event_type" to "account.deletion.requested","event_version" to 4294967297L,"producer" to "identity","occurred_at" to Instant.now(),"aggregate_type" to "account","aggregate_id" to u,
            "payload" to mapOf("accountId" to u,"deletionRequestId" to UUID.randomUUID(),"requestedAt" to Instant.now()))
        failure(400) { deletion.handle(DeletionConsumer.SUBJECT,mapper.writeValueAsBytes(event)) }
        assertThat(count(u,"meals")).isEqualTo(1)
        assertThat(count(u,"account_tombstones")).isZero()
    }
    @Test fun `generated HTTP endpoints support dish item saved and water lifecycle`() {
        val u=user();val created=json(http(u,"POST","/v1/diary/meals",meal()).body()).path("meal")
        val mid=created.path("id").stringValue()
        val dishInput=meal().path("dishes")[0]
        val added=http(u,"POST","/v1/diary/meals/$mid/dishes",confirmation(dishInput))
        assertThat(added.statusCode()).isEqualTo(201)
        val did=json(added.body()).path("id").stringValue()
        assertThat(http(u,"PATCH","/v1/diary/dishes/$did",json("{\"version\":1,\"name\":\"Changed\"}")).statusCode()).isEqualTo(200)
        val item=http(u,"POST","/v1/diary/dishes/$did/items",dishInput.path("items")[0])
        assertThat(item.statusCode()).isEqualTo(201)
        val iid=json(item.body()).path("id").stringValue()
        assertThat(http(u,"DELETE","/v1/diary/items/$iid",version=1).statusCode()).isEqualTo(204)
        assertThat(http(u,"DELETE","/v1/diary/dishes/$did",version=4).statusCode()).isEqualTo(204)
        val saved=http(u,"POST","/v1/saved-dishes",dishInput);assertThat(saved.statusCode()).isEqualTo(201)
        val sid=json(saved.body()).path("id").stringValue()
        assertThat(http(u,"GET","/v1/saved-dishes/$sid").statusCode()).isEqualTo(200)
        assertThat(http(u,"GET","/v1/saved-dishes?limit=1").statusCode()).isEqualTo(200)
        val consume=meal().deepCopy() as ObjectNode;consume.remove("dishes")
        assertThat(http(u,"POST","/v1/saved-dishes/$sid/consume",consume).statusCode()).isEqualTo(201)
        assertThat(http(u,"DELETE","/v1/saved-dishes/$sid",version=1).statusCode()).isEqualTo(204)
        val input=water();val w=http(u,"POST","/v1/water",input);assertThat(w.statusCode()).isEqualTo(201)
        assertThat(http(u,"POST","/v1/water",input).statusCode()).isEqualTo(200)
        val wid=json(w.body()).path("id").stringValue()
        assertThat(http(u,"PATCH","/v1/water/$wid",json("{\"version\":1,\"amountMl\":300}")).statusCode()).isEqualTo(200)
        assertThat(http(u,"GET","/v1/water?date=2026-10-21").statusCode()).isEqualTo(200)
        assertThat(http(u,"DELETE","/v1/water/$wid",version=2).statusCode()).isEqualTo(204)
        assertThat(http(u,"POST","/v1/water",input).statusCode()).isEqualTo(409)
    }
    @Test fun `failed independent publish does not block healthy records and ACK ambiguity reuses event ID`() {
        val u=user();call(u,"createMeal",meal())
        val claims=outbox.claim().filter { mapper.readTree(it.body).path("payload").path("userId").asString()==u.toString() }
        assertThat(claims).hasSize(2)
        val c=claims.first()
        // Broker accepts, process fails before marking the row. A new lease retries the same ID.
        val first=natsConnection.jetStream().publish(c.subject,io.nats.client.impl.Headers().add("Nats-Msg-Id",c.id.toString()),c.body.toByteArray())
        service.jdbc.update("UPDATE outbox_events SET claimed_until=clock_timestamp()-interval '1 second' WHERE user_id=?",u)
        outbox.publishAvailable()
        val duplicate=natsConnection.jetStream().publish(c.subject,io.nats.client.impl.Headers().add("Nats-Msg-Id",c.id.toString()),c.body.toByteArray())
        assertThat(duplicate.seqno).isEqualTo(first.seqno)
        assertThat(outbox.complete(c)).isFalse()
        val another=user();call(another,"createMeal",meal())
        service.jdbc.update("UPDATE outbox_events SET subject='unmatched.subject' WHERE event_id=(SELECT event_id FROM outbox_events WHERE user_id=? LIMIT 1)",another)
        outbox.publishAvailable()
        assertThat(service.jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE user_id=? AND published_at IS NOT NULL",Long::class.java,another)).isEqualTo(1)
        assertThat(service.jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE user_id=? AND claim_id IS NULL AND available_at>clock_timestamp() AND published_at IS NULL",Long::class.java,another)).isEqualTo(1)
        service.jdbc.update("DELETE FROM outbox_events WHERE user_id=?",another)
    }
    @Test fun `poison deletion is durably rejected and following healthy account proceeds`() {
        val bad=user();val good=user();call(bad,"createMeal",meal());call(good,"createMeal",meal())
        fun envelope(u: UUID,version: Long)=service.snapshots.obj("event_id" to UUID.randomUUID(),"event_type" to "account.deletion.requested","event_version" to version,"producer" to "identity","occurred_at" to Instant.now(),"aggregate_type" to "account","aggregate_id" to u,
            "payload" to mapOf("accountId" to u,"deletionRequestId" to UUID.randomUUID(),"requestedAt" to Instant.now()))
        val poison=natsConnection.jetStream().publish(DeletionConsumer.SUBJECT,mapper.writeValueAsBytes(envelope(bad,4294967297L)))
        natsConnection.jetStream().publish(DeletionConsumer.SUBJECT,mapper.writeValueAsBytes(envelope(good,1L)))
        repeat(10) { consumer.poll() }
        assertThat(service.jdbc.queryForObject("SELECT count(*) FROM rejected_events WHERE stream_sequence=?",Long::class.java,poison.seqno)).isEqualTo(1)
        assertThat(count(bad,"meals")).isEqualTo(1);assertThat(count(good,"meals")).isZero()
        assertThat(natsConnection.connected().jetStreamManagement().getConsumerInfo("COOKIE_EVENTS","nutrition-account-deletion-v1").numAckPending).isZero()
    }
    @Test fun `competing publisher claims do not share event leases`() {
        val u=user();repeat(15) { call(u,"createMeal",meal()) }
        val barrier=CyclicBarrier(2)
        val batches=Executors.newFixedThreadPool(2).use { pool -> (1..2).map { pool.submit<List<NutritionOutbox.Claim>> { barrier.await();outbox.claim() } }.map { it.get(10,TimeUnit.SECONDS) } }
        assertThat(batches.flatten().map { it.id }).hasSize(30).doesNotHaveDuplicates()
    }

    @Test fun `raw decimal HTTP inputs preserve micro amounts bounds and canonical retries`() {
        val u=user();val input=meal().toString().replace("\"value\":150","\"value\":0.000001")
        assertThat(http(u,"POST","/v1/diary/meals",raw=input).statusCode()).isEqualTo(201)
        for (equivalent in listOf("1e-6","0.000001000")) {
            assertThat(http(u,"POST","/v1/diary/meals",raw=input.replace("0.000001",equivalent)).statusCode()).isEqualTo(200)
        }
        assertThat(count(u,"outbox_events")).isEqualTo(2)
        for (value in listOf("1000000.00000000001","1e400","0.0000001")) {
            val bad=meal().toString().replace("\"value\":150","\"value\":$value")
            assertThat(http(u,"POST","/v1/diary/meals",raw=bad).statusCode()).describedAs(value).isEqualTo(400)
        }
        assertThat(count(u,"meals")).isEqualTo(1);assertThat(count(u,"outbox_events")).isEqualTo(2)
        assertThat(http(u,"POST","/v1/diary/meals",raw=meal().toString().replace("\"value\":150","\"value\":1000000")).statusCode()).isEqualTo(201)
    }
    @Test fun equivalentEuUsLabelsAndUnknownFiber() {
        fun create(label: String): JsonNode {
            val account = user()
            val input = meal().toString().replace(""" "proteinG":10 """.trim(), label)
                .replace(""" "value":150 """.trim(), """ "value":100 """.trim())
            val result = http(account,"POST","/v1/diary/meals",raw=input)
            assertThat(result.statusCode()).withFailMessage(result.body()).isEqualTo(201)
            val day = events(account).single { it.path("event_type").asString()=="nutrition.day.changed" }
            assertThat(day.path("event_version").asInt()).isEqualTo(3)
            return json(result.body()).path("dayTotals")
        }
        val european = create(""" "proteinG":10,"carbsG":12,"fiberG":5 """.trim())
        val american = create(""" "proteinG":10,"totalCarbohydrateG":17,"fiberG":5 """.trim())
        assertThat(european.path("carbsG").asString()).isEqualTo("12.000")
        assertThat(american.path("carbsG")).isEqualTo(european.path("carbsG"))
        assertThat(american.path("fiberG")).isEqualTo(european.path("fiberG"))
        assertThat(create(""" "proteinG":10,"totalCarbohydrateG":17 """.trim()).path("carbsG").isNull).isTrue()
    }

    @Test fun `large exact totals agree in SQL event bytes and HTTP decimal strings`() {
        val u=user()
        val item="""{"source":{"type":"MANUAL"},"name":"x","baseUnit":"G","amount":{"value":1000000,"unit":"G"},"nutritionPer100":{"calories":1000000}}"""
        val dish="""{"items":[${List(100){item}.joinToString(",")}]}"""
        val small="""{"items":[${item.replace("\"value\":1000000","\"value\":0.1").replace("\"calories\":1000000","\"calories\":1")}]}"""
        val base=meal().deepCopy() as ObjectNode
        base.set("dishes",json("[${(List(9){dish}+small).joinToString(",")}]"))
        val response=http(u,"POST","/v1/diary/meals",raw=base.toString())
        assertThat(base.toString().toByteArray().size).isLessThan(262144)
        assertThat(response.statusCode()).isEqualTo(201)
        val exact="9000000000000.001"
        assertThat(service.jdbc.queryForObject("SELECT document->'nutrition'->>'calories' FROM meals WHERE user_id=?",String::class.java,u)).isEqualTo(exact)
        val dayEvent=events(u).single { it.path("event_type").stringValue()=="nutrition.day.changed" }
        assertThat(dayEvent.path("payload").path("nutritionTotals").path("calories").decimalValue()).isEqualByComparingTo(exact)
        val body=json(response.body())
        assertThat(body.path("meal").path("nutrition").path("calories").stringValue()).isEqualTo(exact)
        assertThat(body.path("dayTotals").path("calories").stringValue()).isEqualTo(exact)
        val clientJson=kotlinx.serialization.json.Json
        val generated=clientJson.decodeFromString(com.cookie.mobile.generated.model.MealCreatedResponse.serializer(),response.body())
        assertThat(generated.meal.nutrition.calories as Any).isEqualTo(exact)
        val roundTrip=clientJson.encodeToString(com.cookie.mobile.generated.model.MealCreatedResponse.serializer(),generated)
        assertThat(json(roundTrip).path("dayTotals").path("calories").stringValue()).isEqualTo(exact)
        outbox.publishAvailable()
        val published=natsConnection.connected().jetStreamManagement().getLastMessage("COOKIE_EVENTS","cookie.events.nutrition.day.changed.v3")
        assertThat(json(String(requireNotNull(published.data))).path("payload").path("nutritionTotals").path("calories").decimalValue()).isEqualByComparingTo(exact)
        assertThat(json(http(u,"GET","/v1/diary/days/2026-10-21").body()).path("total").path("calories").stringValue()).isEqualTo(exact)
    }
    @Test fun `missing HTTP arguments and nonpositive child versions use public invalid input contract`() {
        val u=user();val m=call(u,"createMeal",meal()).body!!.path("meal")
        val paths=listOf("/v1/diary/meals/${m.path("id").stringValue()}","/v1/diary/dishes/${m.path("dishes")[0].path("id").stringValue()}","/v1/diary/items/${m.path("dishes")[0].path("items")[0].path("id").stringValue()}")
        val responses=paths.map { http(u,"DELETE",it) }+http(u,"GET","/v1/water")+paths.flatMap { p -> listOf(0,-1).map { http(u,"DELETE",p,version=it) } }
        responses.forEach {
            assertThat(it.statusCode()).isEqualTo(400)
            assertThat(json(it.body()).path("code").stringValue()).isEqualTo("INVALID_INPUT")
            assertThat(json(it.body()).path("message").isString).isTrue()
        }
        paths.forEach { assertThat(http(u,"DELETE",it,version=2).statusCode()).isEqualTo(409) }
        assertThat(count(u,"outbox_events")).isEqualTo(2)
    }
    @Test fun `request correlation is durable and exact retry does not replace it`() {
        val u=user();val input=meal();val requestId=UUID.randomUUID().toString()
        val created=http(u,"POST","/v1/diary/meals",input,requestId=requestId)
        assertThat(created.statusCode()).isEqualTo(201)
        assertThat(created.headers().firstValue("X-Request-Id").orElseThrow()).isEqualTo(requestId)
        assertThat(events(u).map { it.path("correlation_id").stringValue() }).containsOnly(requestId)
        assertThat(http(u,"POST","/v1/diary/meals",input,requestId=UUID.randomUUID().toString()).statusCode()).isEqualTo(200)
        assertThat(events(u)).hasSize(2)
        assertThat(events(u).map { it.path("correlation_id").stringValue() }).containsOnly(requestId)
    }
    @Test fun `water snapshots recompute first and last times per UTC hour after corrections and deletion`() {
        val u = user()
        fun add(time: String, zone: String = "Europe/Moscow"): String {
            val entry = (water() as ObjectNode).put("consumedAt", time).put("timezone", zone)
            return call(u, "addWaterEntry", entry).body!!.path("id").stringValue()
        }
        fun assertSnapshot(amounts: List<Int>, vararg expected: String) {
            val payload = events(u).maxBy { it.path("aggregate_version").longValue() }.path("payload")
            assertThat(payload.path("hourlyConsumptionTimes").isArray).isTrue()
            assertThat(payload.path("hourlyConsumptionTimes").asSequence().map { it.stringValue() }.toList()).containsExactly(*expected)
            assertThat(payload.path("lastConsumedAt").stringValue()).isEqualTo(expected.lastOrNull())
            assertThat(payload.path("hourlyConsumptionMl").isArray).isTrue()
            assertThat(payload.path("hourlyConsumptionMl").asSequence().map { it.intValue() }.toList()).isEqualTo(amounts)
            assertThat(payload.path("totalMl").intValue()).isEqualTo(amounts.sum())
        }
        val future = add("2026-10-21T13:00:00Z", "UTC")
        val last = add("2026-10-21T11:55:00Z")
        val first = add("2026-10-21T14:05:00+03:00")
        val middle = add("2026-10-21T11:30:00Z")
        assertSnapshot(listOf(750, 250), "2026-10-21T11:05:00Z", "2026-10-21T11:55:00Z", "2026-10-21T13:00:00Z")
        call(u, "deleteWaterEntry", null, "waterEntryId" to first, "ifMatchVersion" to 1)
        assertSnapshot(listOf(500, 250), "2026-10-21T11:30:00Z", "2026-10-21T11:55:00Z", "2026-10-21T13:00:00Z")
        call(u, "updateWaterEntry", json("""{"version":1,"amountMl":350,"consumedAt":"2026-10-21T11:30:00Z"}"""), "waterEntryId" to last)
        assertSnapshot(listOf(600, 250), "2026-10-21T11:30:00Z", "2026-10-21T13:00:00Z")
        call(u, "deleteWaterEntry", null, "waterEntryId" to future, "ifMatchVersion" to 1)
        call(u, "deleteWaterEntry", null, "waterEntryId" to last, "ifMatchVersion" to 2)
        assertSnapshot(listOf(250), "2026-10-21T11:30:00Z")
        call(u, "deleteWaterEntry", null, "waterEntryId" to middle, "ifMatchVersion" to 1)
        assertSnapshot(emptyList())
    }

    @Test fun `daily water bound rejects overflow before commit including updates and moves`() {
        val u=user();seedWater(u)
        val last=water().deepCopy() as ObjectNode;last.put("amountMl",83647)
        val response=http(u,"POST","/v1/water",last)
        assertThat(response.statusCode()).isEqualTo(201)
        val id=json(response.body()).path("id").stringValue()
        val payload = events(u).single().path("payload")
        assertThat(payload.path("totalMl").longValue()).isEqualTo(2147483647L)
        assertThat(payload.path("hourlyConsumptionMl").asSequence().map { it.longValue() }.toList()).containsExactly(2147483647L)
        val one=water().deepCopy() as ObjectNode;one.put("amountMl",1)
        assertThat(http(u,"POST","/v1/water",one).statusCode()).isEqualTo(400)
        assertThat(http(u,"PATCH","/v1/water/$id",json("""{"version":1,"amountMl":83648}""")).statusCode()).isEqualTo(400)
        assertThat(count(u,"water_entries")).isEqualTo(21475);assertThat(count(u,"outbox_events")).isEqualTo(1)
        val other=one.deepCopy();other.put("localDate","2026-10-22");other.put("consumedAt","2026-10-22T12:00:00Z")
        val otherId=json(http(u,"POST","/v1/water",other).body()).path("id").stringValue()
        assertThat(http(u,"PATCH","/v1/water/$otherId",json("""{"version":1,"localDate":"2026-10-21","consumedAt":"2026-10-21T12:00:00Z"}""")).statusCode()).isEqualTo(400)
        assertThat(count(u,"outbox_events")).isEqualTo(2)
    }
    private fun seedWater(u:UUID) {
        service.jdbc.update("""INSERT INTO water_entries(id,user_id,client_generated_id,request_hash,local_date,version,document)
            SELECT gen_random_uuid(),?,gen_random_uuid(),'fixture','2026-10-21',1,
            '{"amountMl":100000,"consumedAt":"2026-10-21T12:00:00Z","localDate":"2026-10-21","timezone":"Europe/Moscow","version":1}'::jsonb
            FROM generate_series(1,21474)""",u)
    }
    @Test fun `provisioning rejects unsafe preexisting effective privileges`() {
        val grants=Path.of("ops/runtime-grants.sql").toFile().readText()
        for (pollute in listOf("ALTER TABLE account_tombstones OWNER TO nutrition_runtime",
            "ALTER SCHEMA public OWNER TO nutrition_runtime",
            "ALTER DATABASE nutrition OWNER TO nutrition_runtime",
            "GRANT UPDATE(user_id) ON account_tombstones TO PUBLIC",
            "GRANT CREATE ON SCHEMA public TO nutrition_runtime",
            "GRANT DELETE ON account_tombstones TO PUBLIC",
            "CREATE ROLE inherited_writer; GRANT inherited_writer TO nutrition_runtime",
            "ALTER DEFAULT PRIVILEGES GRANT DELETE ON TABLES TO PUBLIC")) {
            java.sql.DriverManager.getConnection(postgres.jdbcUrl,postgres.username,postgres.password).use { connection ->
                connection.autoCommit=false
                try {
                    connection.createStatement().use { statement ->
                        statement.execute(pollute)
                        assertThatThrownBy { statement.execute(grants) }.describedAs(pollute).isInstanceOf(java.sql.SQLException::class.java)
                    }
                } finally { connection.rollback() }
            }
        }
    }


    @Test fun `release SQL failure does not prevent healthy independent publish`() {
        val u=user();call(u,"createMeal",meal())
        val ids=service.jdbc.queryForList("SELECT event_id FROM outbox_events WHERE user_id=? ORDER BY event_id",UUID::class.java,u)
        val bad=ids[0];val good=ids[1]
        service.jdbc.update("UPDATE outbox_events SET subject='' WHERE event_id=?",bad)
        val owner=JdbcTemplate(DriverManagerDataSource(postgres.jdbcUrl,postgres.username,postgres.password))
        owner.execute("""CREATE FUNCTION test_release_fault() RETURNS trigger LANGUAGE plpgsql AS ${'$'}${'$'}
            BEGIN IF OLD.event_id='$bad'::uuid AND NEW.claim_id IS NULL AND NEW.published_at IS NULL THEN
            RAISE EXCEPTION 'synthetic release failure'; END IF; RETURN NEW; END ${'$'}${'$'}""")
        owner.execute("CREATE TRIGGER test_release_fault BEFORE UPDATE ON outbox_events FOR EACH ROW EXECUTE FUNCTION test_release_fault()")
        try {
            val claims=outbox.claim().sortedBy { if(it.id==bad) 0 else 1 }
            val ordered=org.mockito.Mockito.spy(outbox)
            org.mockito.Mockito.doReturn(claims).`when`(ordered).claim()
            ordered.publishAvailable()
            assertThat(service.jdbc.queryForObject("SELECT published_at IS NOT NULL FROM outbox_events WHERE event_id=?",Boolean::class.java,good)).isTrue()
            assertThat(service.jdbc.queryForObject("SELECT published_at IS NULL AND claimed_until IS NOT NULL FROM outbox_events WHERE event_id=?",Boolean::class.java,bad)).isTrue()
        } finally {
            owner.execute("DROP TRIGGER test_release_fault ON outbox_events")
            owner.execute("DROP FUNCTION test_release_fault()")
        }
        service.jdbc.update("UPDATE outbox_events SET subject='cookie.events.nutrition.day.changed.v1',claimed_until=clock_timestamp()-interval '1 second' WHERE event_id=?",bad)
        outbox.publishAvailable()
        assertThat(service.jdbc.queryForObject("SELECT published_at IS NOT NULL FROM outbox_events WHERE event_id=?",Boolean::class.java,bad)).isTrue()
    }
    @Test fun `quarantine SQL failure leaves poison unacked and still deletes healthy tail`() {
        repeat(3){consumer.poll()}
        val good=user();call(good,"createMeal",meal())
        fun deletionEvent(version:Int)=service.snapshots.obj("event_id" to UUID.randomUUID(),"event_type" to "account.deletion.requested","event_version" to version,"producer" to "identity","occurred_at" to Instant.now(),"aggregate_type" to "account","aggregate_id" to good,
            "payload" to mapOf("accountId" to good,"deletionRequestId" to UUID.randomUUID(),"requestedAt" to Instant.now()))
        val owner=JdbcTemplate(DriverManagerDataSource(postgres.jdbcUrl,postgres.username,postgres.password))
        owner.execute("CREATE FUNCTION test_quarantine_fault() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE EXCEPTION ''synthetic rejection failure''; END'")
        owner.execute("CREATE TRIGGER test_quarantine_fault BEFORE INSERT ON rejected_events FOR EACH ROW EXECUTE FUNCTION test_quarantine_fault()")
        val bad=natsConnection.jetStream().publish(DeletionConsumer.SUBJECT,mapper.writeValueAsBytes(deletionEvent(2)))
        natsConnection.jetStream().publish(DeletionConsumer.SUBJECT,mapper.writeValueAsBytes(deletionEvent(1)))
        try {
            consumer.poll()
            assertThat(count(good,"meals")).isZero()
            assertThat(service.jdbc.queryForObject("SELECT count(*) FROM rejected_events WHERE stream_sequence=?",Long::class.java,bad.seqno)).isZero()
            assertThat(natsConnection.connected().jetStreamManagement().getConsumerInfo("COOKIE_EVENTS","nutrition-account-deletion-v1").numAckPending).isEqualTo(1)
        } finally {
            owner.execute("DROP TRIGGER test_quarantine_fault ON rejected_events")
            owner.execute("DROP FUNCTION test_quarantine_fault()")
            // The recovery may be pending; test-only pull redelivery cleanup avoids order-dependent tests.
            val cleanup=natsConnection.connected().jetStream().subscribe(null,
                io.nats.client.PullSubscribeOptions.bind("COOKIE_EVENTS","nutrition-account-deletion-v1"))
            natsConnection.connected().jetStreamManagement().deleteConsumer("COOKIE_EVENTS","nutrition-account-deletion-v1")
            org.springframework.test.util.ReflectionTestUtils.setField(consumer,"subscription",null)
            cleanup.unsubscribe()
            // Previously processed deletion envelopes remain inbox-idempotent on durable recreation.
            repeat(3){consumer.poll()}
        }
    }


    @Test fun `generated client accepts saved dish creation and exact replay`() = kotlinx.coroutines.runBlocking<Unit> {
        val u=user();val saved=call(u,"createSavedDish",meal().path("dishes")[0]).body!!
        val input=meal().deepCopy() as ObjectNode;input.remove("dishes")
        val body=kotlinx.serialization.json.Json.decodeFromString(com.cookie.mobile.generated.model.ConsumeSavedDishInput.serializer(),input.toString())
        val engine=io.ktor.client.engine.cio.CIO.create()
        try {
            val client=com.cookie.mobile.generated.api.DiaryApi(baseUrl="http://127.0.0.1:$port/v1",httpClientEngine=engine)
            client.setBearerToken(token(u))
            val first=client.consumeSavedDish(saved.path("id").stringValue(),body)
            val second=client.consumeSavedDish(saved.path("id").stringValue(),body)
            assertThat(first.status).isEqualTo(201);assertThat(second.status).isEqualTo(200)
            assertThat(first.body().id).isEqualTo(second.body().id)
            assertThat(count(u,"outbox_events")).isEqualTo(2)
        } finally { engine.close() }
    }


    @Test fun `actual Notification process consumes Nutrition HTTP outbox events and water boundary`() {
        NotificationProcess(postgres.jdbcUrl,postgres.username,postgres.password,"nats://${nats.host}:${nats.getMappedPort(4222)}").use { notification ->
            val u=user();val response=http(u,"POST","/v1/diary/meals",meal())
            assertThat(response.statusCode()).isEqualTo(201)
            val id=json(response.body()).path("meal").path("id").stringValue()
            val created=events(u).single { it.path("event_type").stringValue()=="nutrition.meal.created" }
            outbox.publishAvailable()
            notification.awaitProjection(u,"MEAL",1)
            assertThat(http(u,"PATCH","/v1/diary/meals/$id",json("""{"version":1,"eatenAt":"2026-10-21T14:00:00Z"}""")).statusCode()).isEqualTo(200)
            outbox.publishAvailable();notification.awaitProjection(u,"MEAL",2)
            // Duplicate the actual producer event before advancing to deletion.
            natsConnection.jetStream().publish("cookie.events.nutrition.meal.created.v1",mapper.writeValueAsBytes(created))
            assertThat(http(u,"DELETE","/v1/diary/meals/$id",version=2).statusCode()).isEqualTo(204)
            outbox.publishAvailable();notification.awaitProjection(u,"MEAL",3)
            // A fresh event ID bypasses inbox dedup: the retained old snapshot must still be rejected by version.
            val stale=created.deepCopy() as ObjectNode;val staleId=UUID.randomUUID();stale.put("event_id",staleId.toString())
            natsConnection.jetStream().publish("cookie.events.nutrition.meal.created.v1",mapper.writeValueAsBytes(stale))
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted {
                assertThat(notification.jdbc.queryForObject("SELECT count(*) FROM inbox_events WHERE event_id=?",Long::class.java,staleId)).isEqualTo(1)
            }
            notification.awaitProjection(u,"MEAL",3)
            assertThat(notification.jdbc.queryForObject("SELECT deleted FROM event_projections WHERE user_id=? AND kind='MEAL'",Boolean::class.java,u)).isTrue()
            seedWater(u)
            val boundary=water().deepCopy() as ObjectNode;boundary.put("amountMl",83647).put("consumedAt","2026-10-21T13:00:00Z")
            assertThat(http(u,"POST","/v1/water",boundary).statusCode()).isEqualTo(201)
            outbox.publishAvailable();notification.awaitProjection(u,"WATER",1)
            assertThat(notification.jdbc.queryForObject("SELECT (payload->>'totalMl')::bigint FROM event_projections WHERE user_id=? AND kind='WATER'",Long::class.java,u)).isEqualTo(2147483647L)
            val times = notification.jdbc.queryForObject(
                "SELECT (payload->'hourlyConsumptionTimes')::text FROM event_projections WHERE user_id=? AND kind='WATER'", String::class.java, u,
            )
            assertThat(times).isNotNull()
            assertThat(json(requireNotNull(times)).asSequence().map { it.stringValue() }.toList())
                .containsExactly("2026-10-21T12:00:00Z", "2026-10-21T13:00:00Z")
            val countBefore=count(u,"outbox_events")
            val overflow=water().deepCopy() as ObjectNode;overflow.put("amountMl",1)
            assertThat(http(u,"POST","/v1/water",overflow).statusCode()).isEqualTo(400)
            assertThat(count(u,"outbox_events")).isEqualTo(countBefore)
            val emptyUser=user();val w=http(emptyUser,"POST","/v1/water",water())
            assertThat(w.statusCode()).isEqualTo(201)
            outbox.publishAvailable();notification.awaitProjection(emptyUser,"WATER",1)
            assertThat(http(emptyUser,"DELETE","/v1/water/${json(w.body()).path("id").stringValue()}",version=1).statusCode()).isEqualTo(204)
            outbox.publishAvailable();notification.awaitProjection(emptyUser,"WATER",2)
            val empty=json(notification.jdbc.queryForObject("SELECT payload::text FROM event_projections WHERE user_id=? AND kind='WATER'",String::class.java,emptyUser)!!)
            assertThat(empty.path("totalMl").longValue()).isZero();assertThat(empty.path("lastConsumedAt").isNull).isTrue()
            // Deterministic claim -> account deletion -> late publish interleaving.
            // Identity's deletion envelope is synthetic; Nutrition publishes its real retained claims.
            val deletedUser=user();assertThat(http(deletedUser,"POST","/v1/diary/meals",meal()).statusCode()).isEqualTo(201)
            val retained=outbox.claim();assertThat(retained).hasSize(2)
            val deletionEnvelope=service.snapshots.obj("event_id" to UUID.randomUUID(),"event_type" to "account.deletion.requested","event_version" to 1,"producer" to "identity","occurred_at" to Instant.now(),"aggregate_type" to "account","aggregate_id" to deletedUser,
                "payload" to mapOf("accountId" to deletedUser,"deletionRequestId" to UUID.randomUUID(),"requestedAt" to Instant.now()))
            val deletionBytes=mapper.writeValueAsBytes(deletionEnvelope)
            deletion.handle(DeletionConsumer.SUBJECT,deletionBytes)
            natsConnection.jetStream().publish(DeletionConsumer.SUBJECT,deletionBytes)
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted {
                assertThat(notification.jdbc.queryForObject("SELECT count(*) FROM account_tombstones WHERE user_id=?",Long::class.java,deletedUser)).isEqualTo(1)
            }
            val latePublisher=org.mockito.Mockito.spy(outbox)
            org.mockito.Mockito.doReturn(retained).`when`(latePublisher).claim()
            latePublisher.publishAvailable()
            val lateMeal=retained.single { it.subject=="cookie.events.nutrition.meal.created.v1" }
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted {
                assertThat(notification.jdbc.queryForObject("SELECT count(*) FROM inbox_events WHERE event_id=?",Long::class.java,lateMeal.id)).isEqualTo(1)
            }
            assertThat(count(deletedUser,"outbox_events")).isZero();assertThat(count(deletedUser,"meals")).isZero()
            assertThat(outbox.complete(lateMeal)).isFalse()
            for(table in listOf("event_projections","settings","reminder_deadlines")) {
                assertThat(notification.jdbc.queryForObject("SELECT count(*) FROM $table WHERE user_id=?",Long::class.java,deletedUser)).isZero()
            }
            assertThat(http(deletedUser,"POST","/v1/diary/meals",meal()).statusCode()).isEqualTo(403)
            for(event in events(u)+events(emptyUser)) {
                if(event.path("event_type").stringValue()=="nutrition.day.changed") continue
                val eventId=UUID.fromString(event.path("event_id").stringValue())
                org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted {
                    assertThat(notification.jdbc.queryForObject("SELECT count(*) FROM inbox_events WHERE event_id=?",Long::class.java,eventId)).isEqualTo(1)
                }
                assertThat(notification.jdbc.queryForObject("SELECT count(*) FROM message_quarantine WHERE event_id=?",Long::class.java,eventId)).isZero()
            }
        }
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings=["1000000.00000000001","1e400"])
    fun `invalid raw numeric literals are rejected without writes`(literal:String) {
        val u=user();val input=meal().toString().replace("\"value\":150","\"value\":$literal")
        val response=http(u,"POST","/v1/diary/meals",raw=input)
        assertThat(response.statusCode()).isEqualTo(400)
        assertThat(json(response.body()).path("code").stringValue()).isEqualTo("INVALID_INPUT")
        assertThat(count(u,"meals")).isZero();assertThat(count(u,"outbox_events")).isZero()
    }
    @Test fun `diary dates outside the Progress range leave the next sequence available`() {
        val user = user()
        fun dated(input: JsonNode, timestamp: String, date: String) = (input as ObjectNode).apply {
            put("localDate", date)
            put(timestamp, "${date}T12:00:00Z")
            put("timezone", "UTC")
        }
        for (date in listOf("0000-12-31", "+10000-01-01")) {
            val meal = http(user, "POST", "/v1/diary/meals", dated(meal(), "eatenAt", date))
            val water = http(user, "POST", "/v1/water", dated(water(), "consumedAt", date))
            assertThat(meal.statusCode()).withFailMessage(meal.body()).isEqualTo(400)
            assertThat(water.statusCode()).withFailMessage(water.body()).isEqualTo(400)
        }
        assertThat(http(user, "GET", "/v1/diary/days/0000-12-31").statusCode()).isEqualTo(400)
        assertThat(http(user, "GET", "/v1/water?date=0000-12-31").statusCode()).isEqualTo(400)
        assertThat(count(user, "meals")).isZero()
        assertThat(count(user, "water_entries")).isZero()
        assertThat(count(user, "outbox_events")).isZero()
        calendar.set("0001-01-01T14:00:00Z","UTC")
        val meal = http(user, "POST", "/v1/diary/meals", dated(meal(), "eatenAt", "0001-01-01"))
        val water = http(user, "POST", "/v1/water", dated(water(), "consumedAt", "9999-12-31"))
        assertThat(meal.statusCode()).withFailMessage(meal.body()).isEqualTo(201)
        assertThat(water.statusCode()).withFailMessage(water.body()).isEqualTo(201)
        val facts = service.jdbc.query(
            "SELECT source_seq, envelope->'payload'->>'localDate' FROM progress_source_facts WHERE user_id=? ORDER BY source_seq",
            { row, _ -> row.getLong(1) to row.getString(2) }, user,
        )
        assertThat(facts).containsExactly(1L to "0001-01-01", 2L to "9999-12-31")
    }
    @Test fun `deletes and moves retract the original proleptic Gregorian date`() {
        val user = user()
        calendar.set("1582-10-10T14:00:00Z","UTC")
        val originalDate = "1582-10-10"
        val newDate = "2026-10-21"
        val originalMeal = json(meal().toString().replace(newDate, originalDate))
        val originalWater = json(water().toString().replace(newDate, originalDate))
        val mealId = call(user, "createMeal", originalMeal).body!!.path("meal").path("id").asString()
        val waterId = call(user, "addWaterEntry", originalWater).body!!.path("id").asString()
        call(user, "deleteMeal", null, "mealId" to mealId, "ifMatchVersion" to 1)
        val move = json("""{"version":1,"localDate":"$newDate","consumedAt":"${newDate}T12:00:00Z"}""")
        call(user, "updateWaterEntry", move, "waterEntryId" to waterId)

        fun snapshots(type: String, field: String) = events(user)
            .filter { it.path("event_type").asString() == type }.map { it.path("payload") }
            .sortedBy { it.path("sourceSeq").longValue() }
            .map { it.path("localDate").asString() to it.path(field).longValue() }
        assertThat(snapshots("nutrition.day.changed", "mealCount"))
            .containsExactly(originalDate to 1L, originalDate to 0L)
        assertThat(snapshots("nutrition.water.changed", "totalMl"))
            .containsExactly(originalDate to 250L, originalDate to 0L, newDate to 250L)
    }
    @Test fun `existing dish and item reject nonpositive versions before conflict comparison`() {
        val u=user();val m=call(u,"createMeal",meal()).body!!.path("meal")
        val dish=m.path("dishes")[0];val item=dish.path("items")[0]
        for((path,id) in listOf("dishes" to dish.path("id").stringValue(),"items" to item.path("id").stringValue())) {
            for(v in listOf(0,-1)) assertThat(http(u,"DELETE","/v1/diary/$path/$id",version=v).statusCode()).isEqualTo(400)
            assertThat(http(u,"DELETE","/v1/diary/$path/$id",version=2).statusCode()).isEqualTo(409)
        }
        assertThat(count(u,"outbox_events")).isEqualTo(2)
        assertThat(http(u,"DELETE","/v1/diary/items/${item.path("id").stringValue()}",version=1).statusCode()).isEqualTo(204)
        assertThat(http(u,"DELETE","/v1/diary/dishes/${dish.path("id").stringValue()}",version=2).statusCode()).isEqualTo(404)
    }

    // Independent build against the old Planner contract. In the combined build only
    // PlannerAssignments is loaded, so the same cases exercise the generated GET.
    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods=false)
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass("com.cookie.nutrition.PlannerAssignments")
    class LegacyContractTestConfig {
        @org.springframework.context.annotation.Bean
        fun syntheticAssignment() = AssignmentReader { user,item,_,_ ->
            providers.calls.add("/internal/v1/plan-items/$item" to providers.selection)
            providers.assignment(user)
        }
    }

    private fun workload(caller: String = "meal_planner") = SignedJWT(
        JWSHeader.Builder(JWSAlgorithm.ES256).keyID(workloadKey.keyID).type(JOSEObjectType("workload+jwt")).build(),
        JWTClaimsSet.Builder().issuer("https://workload.test").audience("nutrition").subject(caller)
            .issueTime(Date.from(Instant.now().minusSeconds(1))).expirationTime(Date.from(Instant.now().plusSeconds(120)))
            .build()).apply { sign(ECDSASigner(workloadKey)) }.serialize()

    private fun planningDay(user: UUID, date: String, delegated: String=token(user), caller: String="meal_planner") =
        com.cookie.nutrition.client.NutritionClient(URI("http://127.0.0.1:$port"),true).day(
            user,java.time.LocalDate.parse(date),listOf(providers.item),workload(caller),delegated)

    @Test fun planningDayChecksBothIdentitiesAndUnknownTotals() {
        val u = user()
        val date = "2026-10-21"
        val empty = planningDay(u,date)
        assertThat(empty.complete).isTrue()
        assertThat(empty.revision).isZero()
        assertThatThrownBy { planningDay(u,date,token(user())) }.isInstanceOf(Exception::class.java)
        assertThatThrownBy { planningDay(u,date,caller="recipe") }.isInstanceOf(Exception::class.java)
        call(u,"createMeal",meal())
        val actual = planningDay(u,date)
        assertThat(actual.complete).isFalse()
        assertThat(actual.total.calories.toBigDecimal()).isEqualByComparingTo("150")
        assertThat(actual.total.carbsG).isNull()
        assertThat(actual.digest).isNotEqualTo(empty.digest)
        assertThat(actual.revision).isOne()
    }

    private fun preview(u: UUID, source: JsonNode, value: String? = null, status: Int = 200): JsonNode {
        val body = service.snapshots.obj("source" to source)
        if (value != null) body.set("consumedAmount",service.snapshots.obj("value" to value,"unit" to "PIECE"))
        val response = http(u,"POST","/v1/diary/recipe/preview",body)
        assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(status)
        return json(response.body())
    }

    private fun confirm(source: JsonNode, shown: JsonNode) = service.snapshots.obj("source" to source,
        "clientGeneratedId" to UUID.randomUUID(), "localDate" to "2026-10-20","eatenAt" to "2026-10-21T01:00:00Z",
        "timezone" to "America/New_York","consumedAmount" to shown.path("consumedAmount"),
        "previewDigest" to shown.path("previewDigest"))

    private fun addRecipe(u: UUID, body: JsonNode, status: Int = 201): JsonNode {
        val response = http(u,"POST","/v1/diary/recipe",body)
        assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(status)
        return json(response.body())
    }

    @Test fun planningDayChecksExpiryAfterTheAccountLock() {
        val u = user()
        val until = Instant.now().plusMillis(1450).truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
        val jwt = token(u,until)
        val server = URI("http://127.0.0.1:$port/internal/v1/nutrition/planning-day")
        val request = HttpRequest.newBuilder(server).header("Authorization","Bearer " + workload())
            .header("Content-Type","application/json").header("X-Cookie-User-Token",jwt)
            .POST(HttpRequest.BodyPublishers.ofString("""{"accountId":"$u","localDate":"2026-10-21","planItemIds":[]}""")).build()
        val response = service.tx.execute {
            service.lock(u)
            val future = HttpClient.newHttpClient().sendAsync(request,HttpResponse.BodyHandlers.ofString())
            Thread.sleep(maxOf(1L,until.toEpochMilli()-System.currentTimeMillis()+30))
            future
        }.get(5,TimeUnit.SECONDS)
        assertThat(response.statusCode()).isEqualTo(401)
        assertThat(response.body()).doesNotContain("calories")
    }

    @Test fun recipeLinkFailureRollsBackMealAndProgress() {
        val u = user()
        val source = providers.source(plan=true,completed=false)
        val command = confirm(source,preview(u,source))
        val owner = JdbcTemplate(DriverManagerDataSource(postgres.jdbcUrl,postgres.username,postgres.password))
        owner.execute("""ALTER TABLE outbox_events ADD CONSTRAINT test_link_failure
            CHECK (subject <> 'cookie.events.nutrition.plan_item_fact.changed.v1') NOT VALID""")
        try {
            addRecipe(u,command,503)
            for (table in listOf("meals","day_versions","progress_source_facts","outbox_events"))
                assertThat(count(u,table)).isZero()
        } finally { owner.execute("ALTER TABLE outbox_events DROP CONSTRAINT test_link_failure") }
        addRecipe(u,command)
        addRecipe(u,command,200)
        assertThat(count(u,"progress_source_facts")).isOne()
        assertThat(count(u,"outbox_events")).isEqualTo(3)
    }

    @Test fun recipeMobileCommandRetainsQuantityIntentAndVersion() = kotlinx.coroutines.runBlocking<Unit> {
        val u = user()
        val engine = io.ktor.client.engine.cio.CIO.create()
        try {
            val client = FoodCommands("http://127.0.0.1:$port/v1",engine,token(u))
            val source = foodCommandJson.decodeFromString<com.cookie.mobile.generated.model.DiaryRecipeSource>(
                providers.source(plan=true,completed=false).toString())
            val amount = com.cookie.mobile.generated.model.DiaryPortion("2.5","PIECE")
            for ((stale,expected) in listOf(
                source.copy(planRevision=7) to FoodProblem.PLAN_CONFLICT,
                com.cookie.mobile.generated.model.DiaryRecipeSource(cookingSessionId=providers.session.toString(),
                    cookingSessionVersion=2) to FoodProblem.RECIPE_CONFLICT)) {
                try {
                    client.preview(stale,amount)
                    fail("Stale previews must be rejected")
                } catch (e: FoodConfirmationFailure) { assertThat(e.problem).isEqualTo(expected) }
            }
            val shown = client.preview(source,amount).body()
            fun command() = com.cookie.mobile.food.EatRecipe(source,shown,kotlinx.datetime.LocalDate.parse("2026-10-20"),
                kotlin.time.Instant.parse("2026-10-20T14:00:00Z"),"UTC")
            val intent = command()
            val fact = client.eat(intent).body()
            val retry = foodCommandJson.decodeFromString<com.cookie.mobile.food.EatRecipe>(foodCommandJson.encodeToString(intent))
            assertThat(client.eat(retry).body().dishId).isEqualTo(fact.dishId)
            val extra = client.eat(command()).body()
            assertThat(extra.dishId).isNotEqualTo(fact.dishId)
            val updated = client.correct(fact,amount.copy(value="3")).body()
            assertThat(updated.version).isEqualTo(2)
            assertThat(client.remove(updated).status).isEqualTo(204)
            assertThat(client.facts(setOf(providers.item.toString())).body().single().dishId).isEqualTo(extra.dishId)
        } finally { engine.close() }
    }

    @Test fun recipeHistoryAndCorrectionsStayPinned() {
        val u = user()
        val source = providers.source(plan=false,completed=false)
        // The resolver canonicalizes explicit zero quantity steps.
        val controls = source.at("/selection/quantitySteps") as tools.jackson.databind.node.ArrayNode
        controls.add(service.snapshots.obj("lineId" to UUID.randomUUID(),"steps" to 0))
        val shown = preview(u,source)
        assertThat(shown.at("/consumedAmount/value").asString()).isEqualTo(if (providers.version2) "3" else "2")
        val command = confirm(source,preview(u,source,"2.5"))
        assertThat(count(u,"meals")).isZero()
        val fact = addRecipe(u,command)
        val id = fact.path("dishId").asString()
        assertThat(fact.at("/nutrition/calories").asString().toBigDecimal()).isEqualByComparingTo("250")
        assertThat(fact.hasNonNull("planItemId")).isFalse()
        val patch = json("""{"version":1,"consumedAmount":{"value":"9","unit":"PIECE"}}""")
        try {
            providers.calories="1600"
            addRecipe(u,command.deepCopy().put("clientGeneratedId",UUID.randomUUID().toString()),409)
            providers.failRead=true
            val calls = providers.calls.size
            val path = "/v1/diary/dishes/$id"
            assertThat(http(u,"POST","$path/items",meal().at("/dishes/0/items/0")).statusCode()).isEqualTo(409)
            assertThat(http(user(),"PATCH","$path/recipe-amount",patch).statusCode()).isEqualTo(404)
            assertThat(http(u,"PATCH","$path/recipe-amount",patch).statusCode()).isEqualTo(200)
            assertThat(http(u,"PATCH","$path/recipe-amount",patch).statusCode()).isEqualTo(409)
            val history = service.snapshots.obj("historyDishId" to id,"historyVersion" to 2)
            preview(user(),history,status=404)
            val previous = preview(u,history)
            assertThat(previous.at("/consumedAmount/value").asString()).isEqualTo("9")
            assertThat(previous.at("/nutrition/calories").asString().toBigDecimal()).isEqualByComparingTo("900")
            val copy = addRecipe(u,confirm(history,previous))
            assertThat(copy.path("dishId").asString()).isNotEqualTo(id)
            assertThat(addRecipe(u,command,200).path("version").asInt()).isEqualTo(2)
            assertThat(providers.calls).hasSize(calls)
            val day = http(u,"GET","/v1/diary/days/2026-10-20")
            assertThat(day.statusCode()).isEqualTo(200)
            assertThat(day.body()).doesNotContain("recipeSnapshot","linkAttempt","canonicalCarbs")
            assertThat(json(day.body()).at("/total/carbsG").asString().toBigDecimal()).isEqualByComparingTo("180")
            assertThat(count(u,"progress_source_facts")).isEqualTo(3)
            assertThat(events(u).filter { it.path("event_type").asString()=="nutrition.day.changed" })
                .allMatch { it.at("/payload/hasFoodEntries").asBoolean() }
        } finally {
            providers.calories="800"
            providers.failRead=false
        }
    }

    @Test fun recipeLinkedFactsOrderRetriesMovesAndRemoval() {
        val u = user()
        val endpoint = "/v1/diary/plan-item-facts"
        val query = service.snapshots.obj("planItemIds" to listOf(providers.item))
        fun facts(account: UUID) = json(http(account,"POST",endpoint,query).body())
        val source = providers.source(plan=true,completed=false)
        source.put("planItemId",providers.item.toString().uppercase())
        val shown = preview(u,source)
        assertThat(shown.at("/consumedAmount/value").asString()).isEqualTo("4")
        assertThat(count(u,"meals")).isZero()
        preview(u,source.deepCopy().put("plannedCookId",UUID.randomUUID().toString()),status=409)
        assertThat(shown.at("/nutrition/calories").asString().toBigDecimal()).isEqualByComparingTo("400.001")
        preview(u,source,"2.73",400)
        assertThat(preview(u,source,"2.5").at("/nutrition/calories").asString().toBigDecimal()).isEqualByComparingTo("250")
        val command = confirm(source,preview(u,source,"3"))
        val first = addRecipe(u,command)
        val id = first.path("dishId").asString()
        val extra = confirm(source,preview(u,source,"2"))
        val barrier = CyclicBarrier(3)
        val replies = Executors.newFixedThreadPool(3).use { pool ->
            List(3) { pool.submit<HttpResponse<String>> { barrier.await(); http(u,"POST","/v1/diary/recipe",extra) } }.map { it.get() }
        }
        assertThat(replies.map { it.statusCode() }.sorted()).containsExactly(200,200,201)
        val second = json(replies.first().body())
        assertThat(second.path("dishId").asString()).isNotEqualTo(id)
        val n = providers.calls.size
        addRecipe(u,extra,200)
        addRecipe(u,extra.deepCopy().put("timezone","America/Chicago"),409)
        assertThat(providers.calls).hasSize(n)
        assertThat(count(u,"progress_source_facts")).isEqualTo(2)
        assertThat(facts(user()).size()).isZero()
        assertThat(facts(u).size()).isEqualTo(2)
        val day = planningDay(u,"2026-10-20")
        assertThat(day.complete).isTrue()
        assertThat(day.total.calories.toBigDecimal()).isEqualByComparingTo("500")
        assertThat(day.linkedCounts[providers.item.toString()]).isEqualTo(2)
        assertThat(planningDay(u,"2026-10-21").linkedPlanItemIds).containsExactly(providers.item)
        val total = call(u,"getDiaryDay",null,"date" to "2026-10-20").body!!.path("total")
        assertThat(total.path("calories").decimalValue()).isEqualByComparingTo("500")
        val dish = "/v1/diary/dishes/$id"
        val meal = "/v1/diary/meals/" + first.path("mealId").asString()
        val patch = json("""{"version":1,"consumedAmount":{"value":"2.5","unit":"PIECE"}}""")
        assertThat(http(u,"PATCH","$dish/recipe-amount",patch).statusCode()).isEqualTo(200)
        val move = json("""{"version":2,"localDate":"2026-10-21","eatenAt":"2026-10-21T12:00:00Z"}""")
        assertThat(http(u,"PATCH",meal,move).statusCode()).isEqualTo(200)
        val moved = facts(u).single { it.path("dishId").asString()==id }
        assertThat(moved.path("localDate").asString()).isEqualTo("2026-10-21")
        assertThat(moved.path("version").asLong()).isEqualTo(3)
        assertThat(http(u,"DELETE",dish,version=2).statusCode()).isEqualTo(409)
        assertThat(http(u,"DELETE",dish,version=3).statusCode()).isEqualTo(204)
        assertThat(facts(u).size()).isOne()
        addRecipe(u,command,409)
        assertThat(http(u,"DELETE","/v1/diary/meals/"+second.path("mealId").asString(),version=1).statusCode()).isEqualTo(204)
        assertThat(facts(u).size()).isZero()
        assertThat(planningDay(u,"2026-10-21").linkedCounts).isEmpty()
        assertThat(providers.calls).hasSize(n)
        val links = events(u).filter { it.path("event_type").asString()=="nutrition.plan_item_fact.changed" }
        assertThat(links).hasSize(6)
        for (envelope in links) {
            assertThat(envelope.path("aggregate_type").asString()).isEqualTo("dish")
            assertThat(envelope.path("aggregate_id")).isEqualTo(envelope.at("/payload/dishId"))
            assertThat(envelope.path("aggregate_version")).isEqualTo(envelope.at("/payload/factVersion"))
            assertThat(envelope.at("/payload/accountId").asString()).isEqualTo(u.toString())
            assertThat(envelope.at("/payload/planItemId").asString()).isEqualTo(providers.item.toString())
            assertThat(envelope.at("/payload/plannedCookId").asString()).isEqualTo(providers.cook.toString())
            assertThat(envelope.path("payload").has("sourceSeq")).isFalse()
        }
        val changes = links.filter { it.path("aggregate_id").asString()==id }
            .map { it.path("payload") }.sortedBy { it.path("factVersion").asLong() }
        assertThat(changes.map { it.path("factVersion").asLong() }).containsExactly(1L,2L,3L,4L)
        assertThat(changes[2].path("previousDate").asString()).isEqualTo("2026-10-20")
        assertThat(changes[2].path("previousDayVersion").asLong()).isEqualTo(4)
        assertThat(changes[2].path("dayVersion").asLong()).isOne()
        assertThat(changes.last().path("active").asBoolean()).isFalse()
        assertThat(links.count { !it.at("/payload/active").asBoolean() }).isEqualTo(2)
        // Force actual JetStream delivery in reverse order and repeat the same event IDs.
        val subject = "cookie.events.nutrition.plan_item_fact.changed.v1"
        for (change in links.sortedByDescending { it.path("aggregate_version").asLong() }) {
            val eventId = change.path("event_id").asString()
            val headers = io.nats.client.impl.Headers().add("Nats-Msg-Id", eventId)
            val sent = natsConnection.jetStream().publish(subject,headers,mapper.writeValueAsBytes(change))
            assertThat(sent.isDuplicate).isFalse()
        }
        repeat(2) { outbox.publishAvailable() }
        assertThat(service.jdbc.queryForObject("""SELECT count(*) FROM outbox_events WHERE user_id=?
            AND subject=? AND published_at IS NOT NULL""",Int::class.java,u,subject)).isEqualTo(6)
    }

    @Test fun recipeCheckBeforeReplacementKeepsOriginalLink() {
        val u = user()
        val source = providers.source(plan=true,completed=true)
        preview(u,source.deepCopy().put("cookingSessionVersion",6),status=409)
        val command = confirm(source,preview(u,source))
        try {
            providers.failRead=true
            addRecipe(u,command,503)
            providers.failRead=false
            providers.foreign=true
            addRecipe(u,command,409)
            providers.foreign=false
            providers.revision=5
            addRecipe(u,command,409)
            providers.revision=7
            providers.projected=false
            if (providers.provesBatch) {
                providers.wrongBatch=true
                addRecipe(u,command,409)
                providers.wrongBatch=false
            } else {
                addRecipe(u,command,409)
                providers.projected=true
            }
            providers.replaced=true
            addRecipe(u,command,409)
            assertThat(events(u)).isEmpty()
            assertThat(count(u,"meals")).isZero()
            providers.replaced=false
            providers.replaceAfterRead=true
            val fact = addRecipe(u,command)
            assertThat(providers.replaced).isTrue()
            assertThat(fact.path("planItemId").asString()).isEqualTo(providers.item.toString())
            assertThat(fact.path("cookingSessionVersion").asLong()).isEqualTo(7L)
            val requests = providers.calls.size
            addRecipe(u,command,200)
            val id = fact.path("dishId").asString()
            val patch = json("""{"version":1,"consumedAmount":{"value":"0.5","unit":"PLAN_FRACTION"}}""")
            assertThat(http(u,"PATCH","/v1/diary/dishes/$id/recipe-amount",patch).statusCode()).isEqualTo(200)
            val day = planningDay(u,"2026-10-20")
            assertThat(day.total.calories.toBigDecimal()).isEqualByComparingTo("200")
            // Explicitly take another portion of yesterday's dish, even after its assignment disappeared.
            val history = service.snapshots.obj("historyDishId" to id,"historyVersion" to 2)
            val more = confirm(history,preview(u,history,"2.5"))
            val extra = addRecipe(u,more)
            assertThat(extra.hasNonNull("planItemId")).isFalse()
            assertThat(extra.path("dishId")).isNotEqualTo(fact.path("dishId"))
            assertThat(addRecipe(u,more,200)).isEqualTo(extra)
            assertThat(http(u,"DELETE","/v1/diary/dishes/$id",version=2).statusCode()).isEqualTo(204)
            val remaining = planningDay(u,"2026-10-20")
            assertThat(remaining.linkedCounts).isEmpty()
            assertThat(remaining.total.calories.toBigDecimal()).isEqualByComparingTo("250")
            assertThat(providers.calls).hasSize(requests)
        } finally {
            providers.failRead=false
            providers.foreign=false
            providers.revision=6
            providers.projected=true
            providers.wrongBatch=false
            providers.replaced=false
            providers.replaceAfterRead=false
        }
    }

    @Test fun savedDishPreviewAndScaledConsumption() {
        val u = user()
        val saved = call(u,"createSavedDish",meal().at("/dishes/0")).body!!
        val path = "/v1/saved-dishes/"+saved.path("id").asString()
        val input = service.snapshots.obj("expectedSavedDishVersion" to 1,"multiplier" to "0.5")
        val shown = http(u,"POST","$path/preview",input)
        assertThat(shown.statusCode()).isEqualTo(200)
        assertThat(json(shown.body()).at("/nutrition/calories").asString().toBigDecimal()).isEqualByComparingTo("75")
        input.put("clientGeneratedId",UUID.randomUUID().toString()).put("localDate","2026-10-21")
            .put("eatenAt","2026-10-21T12:00:00Z").put("timezone","Europe/Moscow")
        val result = http(u,"POST","$path/consume",input)
        assertThat(result.statusCode()).isEqualTo(201)
        assertThat(json(result.body()).at("/nutrition/calories").asString().toBigDecimal()).isEqualByComparingTo("75")
        assertThat(http(u,"POST","$path/consume",input).statusCode()).isEqualTo(200)
    }

    private fun http(u: UUID,method: String,path: String,body: JsonNode?=null,version: Int?=null,token: String=token(u),raw: String?=null,requestId: String?=null,key: String?=null): HttpResponse<String> {
        val builder=HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).header("Authorization","Bearer $token").header("Content-Type","application/json")
        version?.let { builder.header("If-Match-Version",it.toString()) }
        key?.let { builder.header("Idempotency-Key",it) }
        requestId?.let { builder.header("X-Request-Id",it) }
        return HttpClient.newHttpClient().send(builder.method(method,(raw ?: body?.toString())?.let { HttpRequest.BodyPublishers.ofString(it) }?:HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.ofString())
    }
    private fun token(u: UUID, expires: Instant = Instant.now().plusSeconds(600)): String = SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES256).keyID(key.keyID).type(JOSEObjectType("at+jwt")).build(),JWTClaimsSet.Builder().issuer("https://api.cookie.app").audience("cookie-api").subject(u.toString()).jwtID(user().toString()).claim("sid",user().toString()).issueTime(Date.from(Instant.now().minusSeconds(1))).expirationTime(Date.from(expires)).build()).apply { sign(ECDSASigner(key)) }.serialize()
    companion object {
        val workloadKey=ECKeyGenerator(Curve.P_256).keyID("workload").keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.ES256).generate()
        val workloadKeys=Files.createTempFile("workload-jwks-",".json").also {
            Files.writeString(it,JWKSet(workloadKey.toPublicJWK()).toString())
            it.toFile().deleteOnExit()
        }
        val providers = DiaryProviderFixture()
        @org.junit.jupiter.api.AfterAll @JvmStatic fun closeProviders() = providers.close()
        val key=ECKeyGenerator(Curve.P_256).keyID("test").keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.ES256).generate()
        val jwks=Files.createTempFile("nutrition-jwks-",".json").also { Files.writeString(it,JWKSet(key.toPublicJWK()).toString());it.toFile().deleteOnExit() }
        class NatsContainer: GenericContainer<NatsContainer>("nats:2.14.6-alpine")
        @Container @JvmStatic val postgres=PostgreSQLContainer("postgres:18.6").withDatabaseName("nutrition").withUsername("owner").withPassword("test")
            .withCommand("postgres", "-c", "wal_level=logical")
        @Container @JvmStatic val nats=NatsContainer().withCommand("-js").withExposedPorts(4222)
        @DynamicPropertySource @JvmStatic fun properties(r: DynamicPropertyRegistry) {
            providers.register(r)
            r.add("cookie.nutrition.workload-issuer") { "https://workload.test" }
            r.add("cookie.nutrition.workload-jwks-path") { workloadKeys.toString() }
            Flyway.configure().dataSource(postgres.jdbcUrl,postgres.username,postgres.password).load().migrate()
            val owner=JdbcTemplate(DriverManagerDataSource(postgres.jdbcUrl,postgres.username,postgres.password))
            owner.execute("CREATE ROLE nutrition_runtime LOGIN PASSWORD 'runtime-test'")
            val grants=Path.of("ops/runtime-grants.sql").toFile().readText()
            owner.execute(grants)
            r.add("spring.datasource.url",postgres::getJdbcUrl);r.add("spring.datasource.username") { "nutrition_runtime" };r.add("spring.datasource.password") { "runtime-test" }
            r.add("cookie.nutrition.jwks-path") { jwks.toString() };r.add("cookie.nutrition.nats-url") { "nats://${nats.host}:${nats.getMappedPort(4222)}" }
        }
    }
}
