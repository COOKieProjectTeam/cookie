package com.cookie.food_catalog

import com.cookie.mobile.food.*
import com.cookie.mobile.generated.api.DiaryApi
import com.cookie.mobile.generated.api.FoodApi
import com.cookie.mobile.generated.model.DishInput
import com.cookie.testing.ServiceProcesses
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.testcontainers.containers.GenericContainer
import java.net.InetSocketAddress
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock

class FoodCatalogProcessE2eTest : ServiceProcesses() {
    private class Cache : GenericContainer<Cache>("redis:8.2-alpine")
    private val code = "0000000000001"
    private val reject = AtomicInteger()
    private val hits = AtomicInteger()
    private val cards = AtomicInteger()
    private val energy = AtomicInteger(64)

    private fun fixture() = HttpServer.create(InetSocketAddress("127.0.0.1",0),0).apply {
        createContext("/") { exchange ->
            check(exchange.requestHeaders.getFirst("Authorization") == null)
            val search = exchange.requestURI.path == "/search"
            val kcal = energy.get()
            val json = if (search) {
                check(exchange.requestMethod == "POST")
                val query = mapper.readTree(exchange.requestBody)
                check(query.path("page_size").asInt() == 100 && query.path("langs")[0].asString() == "ru")
                val fields = query.path("fields").toList().map { it.asString() }
                check(fields.containsAll(listOf("categories","countries","brands")))
                check(fields.none { it.endsWith("_tags") || it.contains("image") })
                hits.incrementAndGet()
                if (reject.get() != 0) {
                    exchange.responseHeaders.add("Retry-After","90")
                    exchange.sendResponseHeaders(reject.get(),2097153)
                    try { exchange.responseBody.write(ByteArray(2097153)) }
                    catch (_: java.io.IOException) { /* response cancelled after headers */ }
                    finally { exchange.close() }
                    return@createContext
                }
                """{"count":2,"timed_out":false,"hits":[
                    {"code":"$code","product_name_ru":"Йогурт","categories":["en:yogurts","en:dairies"],
                    "brands":["xx:Пример"],"countries":["en:russia"],"nutrition_data_per":"100g","nutriments":{
                    "energy-kcal_100g":64,"proteins_100g":8.7,"fat_100g":2,"carbohydrates_100g":2.8}},
                    {"code":"0000000000002","product_name":"Вода","nutrition_data_per":"100ml",
                    "nutriments":{"energy-kcal_100g":0,"proteins_100g":0,"fat_100g":0,"carbohydrates_100g":0}}]}"""
            } else {
                check(exchange.requestURI.path == "/api/v3.6/product/$code.json")
                val fields = exchange.requestURI.query
                check("categories_tags" in fields && "countries_tags" in fields && "image" !in fields)
                cards.incrementAndGet()
                if (kcal < 0) """{"result":{"id":"product_not_found"}}""" else
                    """{"status":"success","errors":[],"result":{"id":"product_found"},
                    "product":{"code":"$code","product_name":"Йогурт","categories_tags":["en:dairies","en:yogurts"],
                    "brands":"Пример","countries_tags":["en:russia"],"nutrition":{"aggregated_set":{
                    "preparation":"as_sold","per":"100g","nutrients":{"energy-kcal":{"value":$kcal}}}}}}"""
            }.toByteArray()
            exchange.sendResponseHeaders(if (!search && kcal < 0) 404 else 200,json.size.toLong())
            exchange.responseBody.use { it.write(json) }
        }
        start()
    }

    private fun url(service: String) = "http://127.0.0.1:" + ports.getValue(service) + "/v1"

    @Test fun selectedSnapshotsSurviveCommitLossAndDeletion() {
        val off = fixture()
        val engine = CIO.create()
        Cache().withExposedPorts(6379).use { cache ->
            try {
                cache.start()
                cache.execInContainer("redis-cli","set","off:{fixture}:initialized","v1")
                provision("food_catalog")
                migrate("food_catalog")
                db("food_catalog") { it.createStatement().use { sql -> sql.execute("CREATE ROLE food_catalog_maintenance") } }
                repeat(2) { runSqlFile("food_catalog","runtime-grants.sql") }
                val env = mapOf("COOKIE_CATALOG_REDIS_URL" to "redis://${cache.host}:${cache.getMappedPort(6379)}",
                    "COOKIE_OFF_EGRESS" to "fixture", "COOKIE_CATALOG_HMAC" to UUID.randomUUID().toString(),
                    "COOKIE_CATALOG_TEST_PORT" to off.address.port.toString(), "COOKIE_NATS_PROVISION_LOCAL" to "true")
                start("food_catalog",env)
                start("food_catalog",env,"catalog-peer")
                val token = registerAndLogin()
                val uid = UUID.fromString(SignedJWT.parse(token).jwtClaimsSet.subject)
                val second = registerAndLogin()
                val food = FoodApi(baseUrl=url("food_catalog"),httpClientEngine=engine).apply { setBearerToken(token) }
                fun diary() = DiaryApi(baseUrl=url("nutrition"),httpClientEngine=engine,jsonSerializer=foodCommandJson)
                    .apply { setBearerToken(token) }
                val peer = FoodApi(baseUrl=url("catalog-peer"),httpClientEngine=engine).apply { setBearerToken(token) }
                val data = runBlocking {
                    val pages = listOf(food,peer).map { client -> async { client.searchFoods("Йогурт").body() } }.awaitAll()
                    assertThat(pages[0]).isEqualTo(pages[1])
                    pages.first()
                }
                assertThat(hits.get()).isOne()
                val yogurt = data.items.first()
                assertThat(yogurt.category).isEqualTo("YOGURT")
                assertThat(yogurt.brand).isEqualTo("Пример")
                val water = data.items.last().toFoodEntry()
                val now = Clock.System.now()
                val date = LocalDate.parse(now.toString().take(10))
                val meal = runBlocking { diary().createMeal(confirmMeal(listOf(DishInput(listOf(water))),date,now,"UTC")).body().meal }
                val command = confirmFoods(listOf(yogurt.toFoodEntry("150"),water),1)
                val path = "/v1/diary/meals/${meal.id}/dishes"
                // The proxy observes commit and then closes the downstream socket without forwarding headers.
                val dropped = AtomicInteger()
                val proxy = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
                proxy.createContext(path) { ex ->
                    val upstream = HttpRequest.newBuilder(URI(url("nutrition").removeSuffix("/v1") + path))
                        .header("Content-Type","application/json").header("Authorization","Bearer $token")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(ex.requestBody.readAllBytes())).build()
                    dropped.compareAndSet(0,http.send(upstream,HttpResponse.BodyHandlers.discarding()).statusCode())
                    ex.close()
                }
                proxy.start()
                try {
                    val commands = FoodCommands("http://127.0.0.1:${proxy.address.port}/v1",engine,token)
                    assertThat(runCatching { runBlocking { commands.add(meal.id,command) } }.isFailure).isTrue()
                } finally { proxy.stop(0) }
                assertThat(dropped.get()).isEqualTo(201)
                val old = processes.remove("nutrition")!!
                old.destroy()
                check(old.waitFor(15,TimeUnit.SECONDS))
                start("nutrition",mapOf("COOKIE_IDENTITY_JWKS_PATH" to work.resolve("identity-public.json").toString()))
                start("nutrition",mapOf("COOKIE_IDENTITY_JWKS_PATH" to work.resolve("identity-public.json").toString()),"diary-peer")
                val api = diary()
                val diaryPeer = DiaryApi(baseUrl=url("diary-peer"),httpClientEngine=engine,jsonSerializer=foodCommandJson)
                    .apply { setBearerToken(token) }
                runBlocking {
                    assertThat(api.addDishToMeal(meal.id,command).status).isEqualTo(200)
                    val another = confirmFoods(listOf(yogurt.toFoodEntry("100")),2)
                    val attempts = listOf(api,diaryPeer).map { client ->
                        async { client.addDishToMeal(meal.id,another).status }
                    }.awaitAll()
                    assertThat(attempts.sorted()).containsExactly(200,201)
                    val day = api.getDiaryDay(date).body()
                    assertThat(day.meals.single().version).isEqualTo(3)
                    assertThat(day.meals.single().dishes).hasSize(3)
                    assertThat(day.total.calories.toBigDecimal()).isEqualByComparingTo("160")
                    assertThat(day.total.proteinG!!.toBigDecimal()).isEqualByComparingTo("21.75")
                    assertThat(day.total.fatG!!.toBigDecimal()).isEqualByComparingTo("5")
                    assertThat(day.total.carbsG!!.toBigDecimal()).isEqualByComparingTo("7")
                    assertThat(day.total.fiberG).isNull()
                    val recent = api.getRecentFoods().body().items.first()
                    assertThat(recent.category).isEqualTo("YOGURT")
                    assertThat(recent.previousAmount.value).isEqualTo(100.0)
                    assertThat(cards.get()).isZero()
                    energy.set(80)
                    val refreshed = food.refreshSelection(recent)
                    assertThat(refreshed.nutritionPer100.calories).isEqualTo(80.0)
                    assertThat(refreshed.category).isEqualTo(yogurt.category)
                    assertThat(peer.card("1").category).isEqualTo(yogurt.category)
                    assertThat(cards.get()).isOne()
                    energy.set(-1)
                    cache.execInContainer("redis-cli","del","off:v2:card:00000001")
                    assertThat(food.getFoodByBarcode(code).status).isEqualTo(404)
                    val reread = api.getDiaryDay(date).body()
                    val editing = requireNotNull(day.foodEditing)
                    assertThat(editing.editable).isTrue()
                    assertThat(editing.days.last().localDate).isEqualTo(date)
                    // Only the observation time advances between these reads.
                    val observed = requireNotNull(reread.foodEditing).serverNow
                    assertThat(observed).isGreaterThanOrEqualTo(editing.serverNow)
                    assertThat(reread).isEqualTo(day.copy(foodEditing=editing.copy(serverNow=observed)))
                    energy.set(80)
                    assertThat(food.getFoodByBarcode(code).status).isEqualTo(200)
                }
                eventually("Nutrition WAL certifies exactly three source facts") {
                    db("nutrition") { conn ->
                        conn.prepareStatement("SELECT latest_seq,captured_seq,evidence_fault, (SELECT count(*) FROM progress_commit_markers), (SELECT count(*) FROM progress_source_faults) FROM progress_source_accounts WHERE user_id=?").use {
                            it.setObject(1,uid)
                            it.executeQuery().use { row ->
                                assertThat(row.next()).isTrue()
                                val info = "fault=${row.getBoolean(3)} markers=${row.getLong(4)} faults=${row.getLong(5)}"
                                assertThat(row.getBoolean(3)).isFalse()
                                assertThat(row.getLong(4)).isEqualTo(3)
                                assertThat(row.getLong(5)).isZero()
                                assertThat(row.getLong(1)).describedAs("latest_seq $info").isEqualTo(3)
                                assertThat(row.getLong(2)).describedAs("captured_seq $info").isEqualTo(3)
                            }
                        }
                    }
                }
                // Repeated provisioning must preserve the live slot, including confirmed evidence.
                runSqlFile("nutrition", "progress-capture.sql")
                db("nutrition") { conn ->
                    conn.createStatement().use { sql ->
                        sql.executeQuery("""SELECT captured_seq, end_lsn <> '0/0'
                            FROM progress_source_accounts CROSS JOIN progress_wal_cursor""").use { row ->
                            assertThat(row.next()).isTrue()
                            assertThat(row.getLong(1)).isEqualTo(3)
                            assertThat(row.getBoolean(2)).isTrue()
                        }
                    }
                }
                eventually("Progress receives Nutrition day") {
                    val calories = json(call("progress","/v1/progress/days/$date",token)).path("facts").path("caloriesKcal")
                    assertThat(calories.isString || calories.isNumber).isTrue()
                    assertThat(calories.asString().toBigDecimal()).isEqualByComparingTo("160")
                }
                eventually("Notification projects the third meal version") {
                    db("notification") { conn ->
                        conn.prepareStatement("SELECT version FROM event_projections WHERE kind='MEAL' AND user_id=? AND NOT deleted").use {
                            it.setObject(1,uid)
                            it.executeQuery().use { rows ->
                                assertThat(rows.next()).isTrue()
                                assertThat(rows.getLong(1)).isEqualTo(3)
                                assertThat(rows.next()).isFalse()
                            }
                        }
                    }
                }
                expect(call("identity","/v1/auth/account-deletion-requests",token,"POST",
                    mapOf("currentPassword" to ACCOUNT_PASSWORD),true),202)
                // Consumers advance independently. A probe before the local commit could itself
                // spend the OFF budget and cannot establish the post-tombstone guarantee.
                eventually("catalog has committed its tombstone") {
                    db("food_catalog") { conn ->
                        conn.prepareStatement("SELECT count(*) FROM account_tombstones WHERE user_id = ?").use {
                            it.setObject(1,uid)
                            it.executeQuery().use { rows ->
                                assertThat(rows.next()).isTrue()
                                assertThat(rows.getLong(1)).isEqualTo(1)
                            }
                        }
                    }
                }
                eventually("both services deny the deleted account") {
                    expect(call("nutrition","/v1/diary/recent-foods",token),403)
                    expect(call("food_catalog","/v1/foods/search?q=test",token),403)
                }
                expect(call("nutrition",path,second,"POST",mapper.readTree(foodCommandJson.encodeToString(command))),404)
                runBlocking {
                    food.setBearerToken(second)
                    assertThat(food.searchFoods("Йогурт").body()).isEqualTo(data)
                }
                assertThat(hits.get()).isOne()
                runBlocking {
                    peer.setBearerToken(second)
                    val before = cards.get()
                    assertThat(peer.getFoodByBarcode(code).status).isEqualTo(200)
                    assertThat(cards.get()).isEqualTo(before)
                    reject.set(429)
                    val limited = peer.searchFoods("сок")
                    assertThat(limited.status).isEqualTo(429)
                    assertThat(limited.response.headers["Retry-After"]).isEqualTo("90")
                    val other = food.searchFoods("кефир")
                    assertThat(other.status).isEqualTo(429)
                    assertThat(other.response.headers["Retry-After"]!!.toLong()).isBetween(85L,90L)
                    assertThat(hits.get()).isEqualTo(2)
                    cache.execInContainer("redis-cli","del","off:{fixture}:initialized")
                    assertThat(food.searchFoods("молоко").status).isEqualTo(503)
                    assertThat(hits.get()).isEqualTo(2)
                }
            } finally {
                engine.close()
                off.stop(0)
            }
        }
    }
}
