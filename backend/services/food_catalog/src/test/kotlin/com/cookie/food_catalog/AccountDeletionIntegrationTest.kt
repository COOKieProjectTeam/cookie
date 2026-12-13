package com.cookie.food_catalog

import com.cookie.food_catalog.application.Lookup
import com.cookie.food_catalog.application.Results
import com.cookie.food_catalog.configuration.FoodCatalogProperties
import com.cookie.food_catalog.domain.*
import com.cookie.food_catalog.infrastructure.messaging.AccountDeletionConsumer
import com.cookie.food_catalog.infrastructure.off.OffHttp
import com.cookie.food_catalog.infrastructure.off.OffProductClient
import com.cookie.food_catalog.infrastructure.off.OffRequestBudget
import com.cookie.food_catalog.infrastructure.redis.OffCache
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
import com.sun.net.httpserver.HttpServer
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.net.InetSocketAddress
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.assertj.core.api.Assertions.*
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.mock.env.MockEnvironment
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

@Tag("integration")
@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
class AccountDeletionIntegrationTest {
    @Autowired lateinit var mapper: ObjectMapper
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var cache: OffCache
    @Autowired lateinit var redis: StringRedisTemplate
    @Autowired lateinit var budget: OffRequestBudget
    @Autowired lateinit var deletion: AccountDeletionConsumer
    @LocalServerPort var port: Int = 0
    @org.junit.jupiter.api.BeforeEach fun provisionBudget() {
        redis.opsForValue().set("off:{test}:initialized","v1")
    }
    private fun user()=UUID.fromString("01900000-0000-7000-8000-${UUID.randomUUID().toString().takeLast(12)}")
    private fun get(path: String, bearer: String) = HttpClient.newHttpClient().send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).header("Authorization","Bearer $bearer")
            .header("X-User-Id",user().toString()).build(),HttpResponse.BodyHandlers.ofString())
    private fun await(condition: () -> Boolean) {
        repeat(100) { if (condition()) return; Thread.sleep(100) }
        error("condition timed out")
    }
    @Autowired lateinit var meters: io.micrometer.core.instrument.MeterRegistry

    @Test
    @org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension::class)
    fun noSensitiveLabelsOrLogs(output: org.springframework.boot.test.system.CapturedOutput) {
        val marker = "PrivacyCheckMarker"
        val barcode = "0033123755948"
        val subject = user()
        val bearer = token(subject)
        await { get("/readyz","invalid").statusCode() == 200 }
        val invalid = get("/v1/foods/search?q=$marker&cursor=invalid",bearer)
        assertThat(invalid.statusCode()).isEqualTo(400)
        assertThat(invalid.headers().firstValue("Cache-Control").orElse("")).contains("no-store")
        val denied = get("/v1/foods/barcodes/$barcode","invalid")
        assertThat(denied.statusCode()).isEqualTo(401)
        val telemetry = meters.meters.joinToString { it.id.toString() } + output.all
        assertThat(telemetry + invalid.body() + denied.body())
            .doesNotContain(marker,barcode,subject.toString(),bearer)
    }

    @Test fun deletionIsLocalAndCannotBeReverted() {
        val a = user()
        val path = "/v1/foods/barcodes/1"
        val key = "off:v2:card:00000001"
        cache.save(key, Food("1","Молоко",null,Base.ML,Nutrients(50.toBigDecimal(),null,null,null,null,null),
            null,null,"DAIRY"))
        assertThat(redis.getExpire(key)).isBetween(3500L,3600L)
        await { get("/readyz","invalid").statusCode() == 200 }
        assertThat(get(path,"invalid").statusCode()).isEqualTo(401)
        assertThat(get(path,token(a)).statusCode()).isEqualTo(200)
        val subject = "cookie.events.account.deletion.requested.v1"
        val body = """{"event_id":"${user()}","event_version":1,"event_type":"account.deletion.requested",
            "producer":"identity","aggregate_type":"account","aggregate_id":"$a","occurred_at":"${Instant.now()}",
            "payload":{"accountId":"$a","deletionRequestId":"${user()}","requestedAt":"${Instant.now()}"}}"""
        io.nats.client.Nats.connect(brokerUrl()).use { connection ->
            val js = connection.jetStream()
            js.publish(subject,body.replace("version\":1","version\":18446744073709551617").toByteArray())
            repeat(2) { js.publish(subject,body.toByteArray()) }
            await { jdbc.queryForObject("SELECT count(*) FROM account_tombstones",Long::class.java) == 1L &&
                jdbc.queryForObject("SELECT count(*) FROM message_quarantine",Long::class.java) == 1L }
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inbox_events",Long::class.java)).isEqualTo(1)
        assertThat(get(path,token(a)).statusCode()).isEqualTo(403)
        assertThat(get(path,token(user())).statusCode()).isEqualTo(200)
    }

    @Autowired lateinit var snapshots: com.cookie.food_catalog.application.SnapshotStore

    @Test fun searchSnapshotIntegration() {
        val key = "off:{test}:initialized"
        redis.opsForValue().set(key,"v1")
        var count = 0
        val search = com.cookie.food_catalog.application.Search({
            count++
            com.cookie.food_catalog.application.Results((1..43).map {
                Food(it.toString(),"Test $it",null,Base.G,Nutrients(1.toBigDecimal(),null,null,null,null,null),
                    null,null,"GENERIC")
            },false)
        },snapshots,budget)
        val q = "Секретный маркер"
        val first = search.page(q,null)
        val cursor = requireNotNull(first.next)
        val second = search.page(q,cursor)
        val third = search.page(q,second.next)
        assertThat(listOf(first,second,third).map { it.items.size }).containsExactly(20,20,3)
        assertThat((first.items + second.items + third.items).map { it.code }).containsExactlyElementsOf((1..43).map { it.toString() })
        assertThat(third.next).isNull()
        assertThatThrownBy { search.page(q,cursor+"A") }.hasMessage("INVALID_CURSOR")
        assertThatThrownBy { search.page("другой",cursor) }.hasMessage("INVALID_CURSOR")
        val keys = redis.keys("off:v2:search:*")
        assertThat(keys).hasSize(2)
        keys.forEach {
            assertThat(redis.getExpire(it)).isBetween(580L,600L)
            assertThat(it+redis.opsForValue().get(it)).doesNotContain(q,q.lowercase())
        }
        redis.delete(keys)
        assertThatThrownBy { search.page(q,cursor) }.hasMessage("SEARCH_SNAPSHOT_EXPIRED")
        assertThat(count).isOne()
    }

    @Test fun effectivePermissions() {
        for (sql in listOf("UPDATE account_tombstones SET deleted_at=now()","DELETE FROM account_tombstones",
            "TRUNCATE inbox_events","CREATE TABLE bad(id int)","SELECT * FROM flyway_schema_history"))
            assertThatThrownBy { jdbc.execute(sql) }.isInstanceOf(org.springframework.dao.DataAccessException::class.java)
    }

    private fun localOff(server: HttpServer): OffHttp {
        val env = MockEnvironment().withProperty("cookie.catalog.test-port", server.address.port.toString())
        env.setActiveProfiles("test")
        return OffHttp(FoodCatalogProperties(), mapper, SimpleMeterRegistry(), env)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun anUnspecifiedProductDoesNotPauseOtherBarcodes(withAggregate: Boolean) {
        redis.delete(listOf("751", "752").map { "off:v2:card:" + Barcode.key(it) })
        val calls = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v3.6/product/") { exchange ->
            val code = exchange.requestURI.path.substringAfterLast("/").substringBefore(".")
            calls.add(code)
            val aggregate = if (withAggregate && code == "751")
                """"aggregated_set":{"preparation":"as_sold","per":"100g"},""" else ""
            val input = if (code == "751") """{"source":"packaging","preparation":"as_sold","per":"100g",
                "per_quantity":100,"per_unit":"g","unspecified_nutrients":["fiber"]}"""
                else """{"preparation":"as_sold","per":"serving","per_quantity":50,"per_unit":"g",
                "nutrients":{"energy-kcal":{"value":100,"unit":"kcal"}}}"""
            val body = """{"status":"success","result":{"id":"product_found"},"errors":[],
                "product":{"code":"$code","product_name":"Йогурт","nutrition":{$aggregate"input_sets":[$input]}}}"""
                .toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val lookup = Lookup(OffProductClient(localOff(server)), cache, budget)
            val rejected = catchThrowable { lookup.card("751") }
            val next = runCatching { lookup.card("752") }
            assertThat(calls).describedAs("rejected=%s, next=%s", rejected, next.exceptionOrNull())
                .containsExactly("751", "752")
            assertThat(rejected).isInstanceOfSatisfying(CatalogFailure::class.java) {
                assertThat(it.status).isEqualTo(422)
                assertThat(it.code).isEqualTo("FOOD_NOT_USABLE")
            }
            assertThat(next.getOrThrow().nutrients.kcal).isEqualByComparingTo("200")
            assertThat(lookup.card("752").code).isEqualTo("752")
            assertThat(calls).containsExactly("751", "752")
        } finally { server.stop(0) }
    }

    @Test fun errorStatusSurvivesLargeAndTruncatedBodies() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val requests = AtomicInteger()
        server.executor = java.util.concurrent.Executor { Thread.startVirtualThread(it) }
        server.createContext("/") { exchange ->
            val code = if (exchange.requestURI.path.contains("/search")) 503 else 429
            requests.incrementAndGet()
            exchange.responseHeaders.add("Retry-After","90")
            exchange.sendResponseHeaders(code,262145)
            try {
                exchange.responseBody.write(ByteArray(if (code == 429) 262145 else 1))
                exchange.responseBody.flush()
            }
            catch (_: java.io.IOException) { /* response cancelled after headers */ }
            finally { exchange.close() }
        }
        server.start()
        try {
            val http = localOff(server)
            val peer = OffRequestBudget(redis, FoodCatalogProperties().apply { egress = "test" }, meters)
            for ((source,code) in listOf("product" to 429,"search" to 503)) {
                listOf(budget, peer).forEachIndexed { attempt, instance ->
                    val failure = catchThrowable {
                        instance.load(source,"key$attempt",{ null }) {
                            http.send(HttpRequest.newBuilder(URI.create("https://example.invalid/$source")), source=="search")
                        }
                    }
                    assertThat(failure).isInstanceOf(CatalogFailure::class.java)
                    assertThat((failure as CatalogFailure).status).isEqualTo(code)
                    if (attempt == 0) assertThat(failure.retry).describedAs(source).isEqualTo(90)
                    else assertThat(failure.retry).describedAs(source).isBetween(89L,90L)
                }
            }
            assertThat(requests.get()).isEqualTo(2)
        } finally { server.stop(0) }
    }

    @Test fun upstreamFailureChargesEveryAttemptAndPausesPeers() {
        val key = "off:{test}:initialized"
        redis.opsForValue().set(key, "v1")
        var requests = 0
        val error = catchThrowable {
            budget.load<Int>("product", "retry", { null }) {
                requests++
                if (requests == 1) unavailable()
                requests
            }
        }
        // A high jitter may leave no deadline for a second request.
        if (error != null) assertThat(error).hasMessage("SOURCE_UNAVAILABLE")
        val calls = mapper.readTree(redis.opsForValue().get(key)!!).path("product").path("calls").toList()
        assertThat(requests).isBetween(1,2)
        assertThat(calls.map { it.path("owner").asString() }.distinct()).hasSize(requests)
        assertThatThrownBy {
            budget.load<Int>("search","timeout",{ null }) { throw CatalogFailure("SOURCE_UNAVAILABLE",503,30) }
        }.hasMessage("SOURCE_UNAVAILABLE")
        assertThatThrownBy {
            budget.load<Int>("search","different",{ null }) { error("must stay closed") }
        }.hasMessage("SOURCE_UNAVAILABLE")
    }

    @Test fun anUncommittedRetryAfterCannotDisappearWithTheWindow() {
        val key = "off:{test}:initialized"
        // Process died after the upstream response, before completing this reservation.
        redis.opsForValue().set(key, """{"version":1,"search":{"calls":[
          {"time":1,"owner":"lost","flight":"prior","lease":9001}],"pause":0,"failures":0}}""")
        var requests = 0
        assertThatThrownBy { budget.load<Int>("search","new-key",{ null }) { ++requests } }
            .hasMessage("SOURCE_UNAVAILABLE")
        assertThat(requests).isZero()
    }

    @Test fun invalidRedisStateCannotReopenTheBudget() {
        val key = "off:{test}:initialized"
        var requests = 0
        try {
            for (corrupt in listOf("""{"version":1,"product":false}""",
                """{"version":1,"search":{"calls":{},"pause":0,"failures":0}}""")) {
                redis.opsForValue().set(key, corrupt)
                budget.probe()
                val failure = catchThrowable {
                    budget.load<Int>("product", "invalid", { null }) { ++requests }
                }
                assertThat(requests).isZero()
                assertThat(failure).hasMessage("SOURCE_UNAVAILABLE")
                assertThat(budget.ready()).isFalse()
                assertThat(redis.opsForValue().get(key)).isEqualTo(corrupt)
            }
        } finally { provisionBudget() }
    }

    @Test fun budgetFailsClosedAndChargesBeforeSending() {
        val key = "off:{test}:initialized"
        redis.delete(key)
        var calls = 0
        fun fetch() = budget.load<Int>("product", "example", { null }) { ++calls }
        assertThatThrownBy { fetch() }.hasMessage("SOURCE_UNAVAILABLE")
        redis.opsForValue().set(key, "v1")
        repeat(12) { fetch() }
        val state = mapper.readTree(redis.opsForValue().get(key)!!)
        assertThat(state.path("product").path("calls").toList().map { it.path("owner").asString() }.distinct()).hasSize(12)
        assertThatThrownBy { fetch() }.hasMessage("RATE_LIMITED")
        assertThat(calls).isEqualTo(12)
    }
    @Test fun redisRetryAfterIncludesTheMinuteWindow() {
        val key = "off:{test}:initialized"
        for (used in listOf(0,5)) {
            redis.opsForValue().set(key,"v1")
            repeat(used) { budget.load<Int>("search","success$it",{ null }) { it } }
            var calls = 0
            repeat(2) {
                val failure = catchThrowable {
                    budget.load<Int>("search","limited$it",{ null }) {
                        calls++
                        throw CatalogFailure("RATE_LIMITED",429,1)
                    }
                } as CatalogFailure
                if (used == 0) assertThat(failure.retry).isBetween(2L,4L)
                else assertThat(failure.retry).isBetween(59L,60L)
            }
            assertThat(calls).isOne()
        }
    }

    @Test fun readinessTracksRedisAndLivenessStaysIndependent() {
        val key = "off:{test}:initialized"
        redis.opsForValue().set(key,"v1")
        fun status(path: String) = get(path,"invalid").statusCode()
        await { status("/readyz") == 200 }
        val bearer = token(user())
        val searchPath = "/v1/foods/search?q=milk"
        val cardPath = "/v1/foods/barcodes/749"
        val snapshot = snapshots.save(snapshots.key("milk"), Results(emptyList(), false))
        val cursor = snapshots.cursor(snapshot, 20)
        val before = offRequests.get()
        fun assertUnavailable(path: String) {
            val response = get(path, bearer)
            assertThat(response.statusCode()).describedAs(path).isEqualTo(503)
            assertThat(mapper.readTree(response.body()).path("code").asString()).isEqualTo("SOURCE_UNAVAILABLE")
            assertThat(offRequests.get()).isEqualTo(before)
        }
        val docker = redisServer.dockerClient
        docker.pauseContainerCmd(redisServer.containerId).exec()
        try {
            await { status("/readyz") == 503 }
            assertThat(status("/healthz")).isEqualTo(200)
            assertUnavailable(searchPath)
            assertUnavailable("$searchPath&cursor=$cursor")
            assertUnavailable(cardPath)
        } finally { docker.unpauseContainerCmd(redisServer.containerId).exec() }
        await { status("/readyz") == 200 }
        assertThat(redis.opsForValue().get(key)).isEqualTo("v1")
        val prefix = "off:v2:search:" + snapshot.key
        redis.delete(listOf(prefix, "$prefix:${snapshot.id}", key))
        try {
            await { status("/readyz") == 503 }
            assertUnavailable(searchPath)
            assertUnavailable(cardPath)
        } finally { redis.opsForValue().set(key, "v1") }
    }

    @Test fun mvcAndFilterShareAnErrorEnvelope() {
        fun post(size: Int) = HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI("http://127.0.0.1:$port/v1/foods/search"))
                .POST(HttpRequest.BodyPublishers.ofByteArray(ByteArray(size))).build(),HttpResponse.BodyHandlers.ofString())
        fun verify(response: HttpResponse<String>, status: Int, code: String) {
            assertThat(response.statusCode()).isEqualTo(status)
            val body = mapper.readTree(response.body())
            assertThat(body.path("code").asString()).isEqualTo(code)
            assertThat(body.has("message")).isFalse()
            assertThat(UUID.fromString(body.path("requestId").asString()).toString())
                .isEqualTo(response.headers().firstValue("X-Request-Id").orElseThrow())
            assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store")
        }
        await { get("/readyz","invalid").statusCode() == 200 }
        val unauthorized = get("/v1/foods/barcodes/1","bad")
        assertThat(unauthorized.headers().firstValue("WWW-Authenticate").orElse("")).isEqualTo("Bearer")
        verify(unauthorized,401,"INVALID_ACCESS_TOKEN")
        val method = post(0)
        verify(method,405,"HTTP_ERROR")
        assertThat(method.headers().firstValue("Allow").orElse("")).contains("GET")
        verify(post(262145),413,"PAYLOAD_TOO_LARGE")
        verify(get("/v1/foods/search?q=milk" + "!".repeat(117),token(user())),400,"INVALID_INPUT")
    }

    @Test fun redisWindowCoversSubmissionAfterReservation() {
        val key = "off:{test}:initialized"
        redis.opsForValue().set(key,"v1")
        fun recorded() = mapper.readTree(redis.opsForValue().get(key)!!).path("search").path("calls")[0].path("time").longValue()
        val reserved = budget.load<Long>("search","delayed",{ null }) {
            val timestamp = recorded()
            Thread.sleep(120)
            timestamp
        }
        assertThat(recorded()).isGreaterThanOrEqualTo(reserved + 50L)
    }

    private fun token(u: UUID): String = SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES256).keyID(key.keyID).type(JOSEObjectType("at+jwt")).build(),JWTClaimsSet.Builder().issuer("https://api.cookie.app").audience("cookie-api").subject(u.toString()).jwtID(user().toString()).claim("sid",user().toString()).issueTime(Date.from(Instant.now().minusSeconds(1))).expirationTime(Date.from(Instant.now().plusSeconds(600))).build()).apply { sign(ECDSASigner(key)) }.serialize()
    companion object {
        val key=ECKeyGenerator(Curve.P_256).keyID("test").keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.ES256).generate()
        val jwks = HttpServer.create(InetSocketAddress("127.0.0.1",0),0).apply {
            createContext("/v1/auth/jwks") { exchange ->
                val data = JWKSet(key.toPublicJWK()).toString().toByteArray()
                exchange.sendResponseHeaders(200,data.size.toLong())
                exchange.responseBody.use { it.write(data) }
            }
            start()
        }
        val offRequests = AtomicInteger()
        val offServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                offRequests.incrementAndGet()
                exchange.sendResponseHeaders(503, -1)
                exchange.close()
            }
            start()
        }
        @org.junit.jupiter.api.AfterAll @JvmStatic fun stop() {
            jwks.stop(0)
            offServer.stop(0)
        }
        class RedisContainer: GenericContainer<RedisContainer>("redis:8.2-alpine")
        @Container @JvmStatic val redisServer=RedisContainer().withExposedPorts(6379)
        fun brokerUrl() = "nats://${nats.host}:${nats.getMappedPort(4222)}"
        class NatsContainer: GenericContainer<NatsContainer>("nats:2.14.6-alpine")
        @Container @JvmStatic val postgres=PostgreSQLContainer("postgres:18.6").withDatabaseName("food_catalog").withUsername("owner").withPassword("test")
            .withCommand("postgres", "-c", "wal_level=logical")
        @Container @JvmStatic val nats=NatsContainer().withCommand("-js").withExposedPorts(4222)
        @DynamicPropertySource @JvmStatic fun properties(r: DynamicPropertyRegistry) {
            Flyway.configure().dataSource(postgres.jdbcUrl,postgres.username,postgres.password).load().migrate()
            val owner=JdbcTemplate(DriverManagerDataSource(postgres.jdbcUrl,postgres.username,postgres.password))
            owner.execute("CREATE ROLE food_catalog_runtime LOGIN PASSWORD 'runtime-test'")
            val grants=Path.of("ops/runtime-grants.sql").toFile().readText()
            owner.execute("CREATE ROLE food_catalog_maintenance")
            repeat(2) { owner.execute(grants) }
            r.add("spring.datasource.url",postgres::getJdbcUrl);r.add("spring.datasource.username") { "food_catalog_runtime" };r.add("spring.datasource.password") { "runtime-test" }
            r.add("cookie.catalog.jwks-url") { "http://127.0.0.1:${jwks.address.port}/v1/auth/jwks" }
            r.add("cookie.catalog.nats-url",::brokerUrl)
            r.add("cookie.catalog.provision-local-broker") { true }
            r.add("cookie.catalog.test-port") { offServer.address.port }
            r.add("cookie.catalog.egress") { "test" }
            r.add("cookie.catalog.hmac") { UUID.randomUUID().toString() }
            r.add("spring.data.redis.url") { "redis://${redisServer.host}:${redisServer.getMappedPort(6379)}" }
        }
    }
}
