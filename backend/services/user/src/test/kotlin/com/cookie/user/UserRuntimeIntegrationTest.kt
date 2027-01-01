package com.cookie.user

import com.cookie.user.client.UserPlanningClient
import com.cookie.user.client.UserPlanningFailure
import com.cookie.user.client.generated.model.PlanningWindow
import com.cookie.user.client.generated.model.ScheduledPlanningWindow
import com.cookie.user.client.generated.model.PlanningActivation
import com.cookie.user.application.UserService
import com.cookie.user.generated.model.CreateCheatDayInput
import com.cookie.user.messaging.UserBroker
import com.cookie.user.persistence.AcceptedGoalHistory
import com.cookie.user.persistence.GoalAcceptanceService
import com.cookie.user.persistence.JdbcUserStore
import com.cookie.user.security.IdentityTokens
import com.cookie.user.transport.ProfileController
import org.springframework.mock.web.MockHttpServletRequest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import com.cookie.user.messaging.UserConsumer
import com.cookie.user.messaging.UserPublisher
import com.cookie.user.persistence.LifecycleEvents
import com.nimbusds.jose.*
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.*
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import io.nats.client.Nats
import io.nats.client.PullSubscribeOptions
import io.nats.client.api.ConsumerConfiguration
import io.nats.client.api.AckPolicy
import org.assertj.core.api.Assertions.*
import org.awaitility.Awaitility.await
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.*
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.*
import java.time.*
import java.util.Date
import java.util.UUID

/** Actual User HTTP/DB/JetStream runtime, with a fixture Identity JWKS and lifecycle producer.
 * This is not real Identity-to-User E2E. */
@Tag("integration")
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class UserRuntimeIntegrationTest {
    private val mapper=JsonMapper.builder().findAndAddModules().build()
    private val key=ECKeyGenerator(Curve.P_256).algorithm(JWSAlgorithm.ES256).keyUse(KeyUse.SIGNATURE).keyID("test-key").generate()
    private val keys by lazy { java.nio.file.Files.createTempDirectory("user-planning-test").also { it.toFile().deleteOnExit() } }
    private val workloadKey = ECKeyGenerator(Curve.P_256).keyID("workload").generate()
    private val grantKey = ECKeyGenerator(Curve.P_256).keyID("grant").generate()
    private val http=HttpClient.newHttpClient()
    private lateinit var jwks:HttpServer
    private lateinit var context:ConfigurableApplicationContext
    private lateinit var jdbc:JdbcTemplate
    private lateinit var capture: TestCommitCapture
    private var port=0
    @BeforeAll fun setup() {
        val source=DriverManagerDataSource(postgres.jdbcUrl,postgres.username,postgres.password)
        jdbc=JdbcTemplate(source)
        jdbc.execute("CREATE ROLE user_app LOGIN PASSWORD 'test-only-runtime'")
        Flyway.configure().dataSource(source).load().migrate()
        capture = TestCommitCapture(postgres, jdbc)
        jwks=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        jwks.createContext("/jwks") { exchange ->
            val bytes=JWKSet(key.toPublicJWK()).toString().toByteArray()
            exchange.sendResponseHeaders(200,bytes.size.toLong());exchange.responseBody.use { it.write(bytes) }
        }
        jwks.start()
        val workloads = java.nio.file.Files.writeString(keys.resolve("workload.json"), JWKSet(workloadKey.toPublicJWK()).toString())
        val grants = java.nio.file.Files.writeString(keys.resolve("grants.json"), JWKSet(grantKey.toPublicJWK()).toString())
        workloads.toFile().deleteOnExit()
        grants.toFile().deleteOnExit()
        context=SpringApplicationBuilder(UserApplication::class.java).run(
            "--spring.profiles.active=test","--server.port=0","--server.address=127.0.0.1",
            "--spring.datasource.url=${postgres.jdbcUrl}","--spring.datasource.username=user_app","--spring.datasource.password=test-only-runtime",
            "--cookie.user.workload-issuer=https://workloads.test", "--cookie.user.workload-jwks-path=$workloads",
            "--cookie.user.planning-issuer=https://grants.test", "--cookie.user.planning-jwks-path=$grants",
            "--cookie.user.jwks-url=http://127.0.0.1:${jwks.address.port}/jwks",
            "--cookie.user.nats-url=nats://${nats.host}:${nats.getMappedPort(4222)}")
        port=(context as WebServerApplicationContext).webServer!!.port
        context.getBean(UserBroker::class.java).connection()
    }
    @AfterAll fun stop() { if (::capture.isInitialized) capture.close(); if(::context.isInitialized) context.close();if(::jwks.isInitialized) jwks.stop(0) }
    private fun id():UUID { val r=UUID.randomUUID();return UUID((System.currentTimeMillis() shl 16) or 0x7000 or (r.mostSignificantBits and 0xfff),r.leastSignificantBits) }
    private fun token(user:UUID,issuer:String="https://api.cookie.app"):String = SignedJWT(
        JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType("at+jwt")).keyID(key.keyID).build(),
        JWTClaimsSet.Builder().issuer(issuer).audience("cookie-api").subject(user.toString()).jwtID(id().toString()).claim("sid",id().toString())
            .issueTime(Date()).expirationTime(Date.from(Instant.now().plusSeconds(600))).build()).also { it.sign(ECDSASigner(key)) }.serialize()
    private fun send(method:String,path:String,token:String?=null,body:String?=null,key:UUID?=null):HttpResponse<String> {
        val b=HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(10))
        token?.let { b.header("Authorization","Bearer $it") };key?.let { b.header("Idempotency-Key",it.toString()) }
        body?.let { b.header("Content-Type","application/json") }
        return http.send(b.method(method,body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.ofString())
    }
    private fun signed(key: ECKey, type: String, claims: JWTClaimsSet.Builder) = SignedJWT(
        JWSHeader.Builder(JWSAlgorithm.ES256).keyID(key.keyID).type(JOSEObjectType(type)).build(),
        claims.audience("user").jwtID(id().toString()).issueTime(Date())
            .expirationTime(Date.from(Instant.now().plusSeconds(120))).build()
    ).also { it.sign(ECDSASigner(key)) }.serialize()

    private fun workload(caller: String) = signed(workloadKey, "workload+jwt",
        JWTClaimsSet.Builder().issuer("https://workloads.test").subject(caller))

    private fun signGrant(account: UUID, period: UUID, window: ScheduledPlanningWindow? = null): String {
        val scope = if (window == null) "user.planning.calendar" else "user.planning.scheduled"
        val claims = JWTClaimsSet.Builder().issuer("https://grants.test").subject(account.toString())
            .claim("azp", "meal_planner").claim("grantId", id().toString()).claim("grantRevision", 1L)
            .claim("subscriptionPeriodId", period.toString()).claim("scope", listOf(scope))
        if (window != null) claims.claim("weekStart", window.weekStart.toString()).claim("weekEnd", window.weekEnd.toString())
            .claim("cycleId", window.cycleId.toString()).claim("jobId", window.jobId.toString())
        return signed(grantKey, "planning-grant+jwt", claims)
    }

    @Test fun ingredientExclusionsRejectPlanningOptionsAndReplayCanonicalSets() {
        val jwt = token(id())
        val path = "/v1/me/ingredient-exclusions"
        fun read(auth: String) = mapper.readTree(send("GET", path, auth).body())
        val initial = read(jwt)
        assertThat(initial.properties().map { it.key }).containsExactlyInAnyOrder("planningRevision", "excludedIngredientIds")
        assertThat(initial.path("planningRevision").longValue()).isOne()
        assertThat(initial.path("excludedIngredientIds").toList()).isEmpty()
        val key = UUID.randomUUID()
        val first = id()
        val last = UUID.fromString("f7777777-7777-4777-8777-777777777777")
        val input = """{"expectedRevision":1,"excludedIngredientIds":["$last","$first"]}"""
        val response = send("PATCH", path, jwt, input, key)
        assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(200)
        val changed = mapper.readTree(response.body())
        assertThat(changed.path("excludedIngredientIds").toList().map { it.stringValue() })
            .containsExactly(first.toString(), last.toString())
        assertThat(changed.path("planningRevision").longValue()).isEqualTo(2)
        assertThat(read(jwt)).isEqualTo(changed)
        assertThat(read(token(id()))).isEqualTo(initial)
        assertThat(send("PATCH", path, jwt, input, UUID.randomUUID()).statusCode()).isEqualTo(409)
        val excessive = List(257) { id() }
        for (invalid in listOf("null", """["abc"]""", """["$first","$first"]""", mapper.writeValueAsString(excessive))) {
            assertThat(send("PATCH", path, jwt, """{"expectedRevision":2,"excludedIngredientIds":$invalid}""",
                UUID.randomUUID()).statusCode()).isEqualTo(400)
        }
        for (extra in listOf("mealTemplate", "weekdayActiveMinutes", "preferredDifficulty", "batchCookingPreference")) {
            assertThat(send("PATCH", path, jwt, """{"expectedRevision":2,"excludedIngredientIds":[],"$extra":1}""",
                UUID.randomUUID()).statusCode()).isEqualTo(400)
        }
        val empty = """{"expectedRevision":2,"excludedIngredientIds":[]}"""
        val cleared = send("PATCH", path, jwt, empty, UUID.randomUUID())
        assertThat(cleared.statusCode()).isEqualTo(200)
        assertThat(read(jwt).path("excludedIngredientIds").toList()).isEmpty()
        val reordered = """{"expectedRevision":1,"excludedIngredientIds":["$first","$last"]}"""
        assertThat(send("PATCH", path, jwt, reordered, key).body()).isEqualTo(response.body())
        assertThat(send("PATCH", path, jwt, empty, key).statusCode()).isEqualTo(409)
        assertThat(read(jwt).path("planningRevision").longValue()).isEqualTo(3)
        assertThat(mapper.readTree(send("GET", "/v1/me/profile", jwt).body()).path("version").longValue()).isOne()
    }

    @Test fun generatedPlanningClientSeparatesWorkloadsAndNeverBootstraps() {
        val user = id()
        val period = id()
        val caller = workload("meal_planner")
        val client = UserPlanningClient(URI.create("http://127.0.0.1:$port"), allowLocalHttp = true)
        val start = LocalDate.now(ZoneOffset.UTC).plusDays(2)
        val window = ScheduledPlanningWindow(accountId = user, weekStart = start, jobId = id(), cycleId = id(), weekEnd = start.plusDays(6))
        val activation = PlanningActivation(user, period)
        val grant = signGrant(user, period, window)
        fun checkError(status: Int, block: () -> Unit) {
            val error = assertThrows<UserPlanningFailure> { block() }
            assertThat(error.status).withFailMessage(error.code ?: "Missing error").isEqualTo(status)
        }
        checkError(409) { client.call(caller) { it.getScheduledUserPlanningContext(grant, window) } }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM profiles WHERE user_id=?", Int::class.java, user)).isZero()
        activate(user)
        await().atMost(Duration.ofSeconds(10)).until {
            jdbc.queryForObject("SELECT captured_seq=latest_seq FROM progress_source_accounts WHERE user_id=?",
                Boolean::class.java, user) == true
        }
        val calendar = client.call(caller) { it.getPlanningCalendarContext(signGrant(user, period), activation) }
        assertThat(calendar.accountId).isEqualTo(user)
        val first = client.call(caller) { it.getScheduledUserPlanningContext(grant, window) }
        assertThat(first.days).hasSize(7)
        assertThat(first.goal).isNull()
        assertThat(first.days.all { it.targets == null }).isTrue()
        val jwt = token(user)
        val publicWindow = PlanningWindow(user, start, window.weekEnd)
        val delegated = client.call(caller) { it.getUserPlanningContext(jwt, publicWindow) }
        assertThat(delegated.contextDigest).isEqualTo(first.contextDigest)
        checkError(403) { client.call(workload("recipe")) { it.getUserPlanningContext(jwt, publicWindow) } }
        checkError(403) { client.call(caller) { it.getCookingRestrictions(jwt) } }
        checkError(403) { client.call(caller) { it.getUserPlanningContext(token(id()), publicWindow) } }
        checkError(403) { client.call(caller) { it.getScheduledUserPlanningContext(grant, window.copy(jobId = id())) } }
        checkError(403) { client.call(caller) { it.getScheduledUserPlanningContext(grant,
            window.copy(weekStart = start.plusDays(1), weekEnd = start.plusDays(7))) } }
        checkError(401) { client.call(jwt) { it.getScheduledUserPlanningContext(grant, window) } }
        val patch = send("PATCH", "/v1/me/profile", jwt, """{"version":1,"allergies":["MILK"]}""", UUID.randomUUID())
        assertThat(patch.statusCode()).isEqualTo(200)
        await().atMost(Duration.ofSeconds(10)).until {
            jdbc.queryForObject("SELECT captured_seq=latest_seq FROM progress_source_accounts WHERE user_id=?",
                Boolean::class.java, user) == true
        }
        val updated = client.call(caller) { it.getScheduledUserPlanningContext(grant, window) }
        assertThat(updated.contextDigest).isNotEqualTo(first.contextDigest)
        assertThat(updated.planningRevision).isGreaterThan(first.planningRevision)
        assertThat(updated.safety.allergies).containsExactly("MILK")

        val ingredient = id()
        val input = """{"expectedRevision":${updated.planningRevision},"excludedIngredientIds":["$ingredient"]}"""
        val saved = send("PATCH", "/v1/me/ingredient-exclusions", jwt, input, UUID.randomUUID())
        assertThat(saved.statusCode()).withFailMessage(saved.body()).isEqualTo(200)
        val revision = mapper.readTree(saved.body()).path("planningRevision").longValue()
        val manual = client.call(caller) { it.getUserPlanningContext(jwt, publicWindow) }
        val scheduled = client.call(caller) { it.getScheduledUserPlanningContext(grant, window) }
        assertThat(manual.contextDigest).isNotEqualTo(updated.contextDigest).isEqualTo(scheduled.contextDigest)
        assertThat(manual.safety.excludedIngredientIds).containsExactly(ingredient)
        assertThat(manual.safety).isEqualTo(scheduled.safety)
        assertThat(manual.planningRevision).isEqualTo(revision)
        checkError(409) { client.call(workload("recipe")) { it.getCookingRestrictions(jwt) } }
        // Fixture for the completed onboarding required by the Recipe endpoint.
        jdbc.update("UPDATE profiles SET onboarding_completed=true WHERE user_id=?", user)
        val cooking = client.call(workload("recipe")) { it.getCookingRestrictions(jwt) }
        assertThat(cooking).isEqualTo(manual.safety)
    }

    @Test fun planningClientsNeverUseOldGoalsFromTheUserJournal() {
        val user = id()
        activate(user)
        val store = context.getBean(JdbcUserStore::class.java)
        val date = LocalDate.now(ZoneOffset.UTC)
        val range = mapOf("kind" to "RANGE", "low" to 2100, "center" to 2200, "high" to 2300)
        val goal = mapOf(
            "id" to id(), "revision" to 1, "effectiveFrom" to date, "outcome" to "CALCULATED",
            "calories" to range, "proteinG" to mapOf("kind" to "RANGE", "low" to 105, "center" to 110, "high" to 115),
            "fatG" to mapOf("kind" to "RANGE", "low" to 173.33, "center" to 182.22, "high" to 191.11),
            "carbsG" to mapOf("kind" to "UPPER_LIMIT", "high" to 30),
            "fiberG" to mapOf("kind" to "AT_LEAST", "low" to 31),
        )
        // Supply a synthetic accepted goal through the same commit journal as Health results.
        store.transactions.executeWithoutResult {
            store.lock(user)
            store.jdbc.update("UPDATE profiles SET onboarding_completed=true,goal_revision=1 WHERE user_id=?", user)
            store.event(user, "user.goal.changed", store.bump(user),
                mapOf("userId" to user, "nutritionGoalVersion" to goal), 2)
        }
        await().atMost(Duration.ofSeconds(10)).until {
            jdbc.queryForObject("SELECT captured_seq=latest_seq FROM progress_source_accounts WHERE user_id=?",
                Boolean::class.java, user) == true
        }
        val client = UserPlanningClient(URI.create("http://127.0.0.1:$port"), allowLocalHttp = true)
        val caller = workload("meal_planner")
        val window = ScheduledPlanningWindow(accountId = user, jobId = id(), cycleId = id(), weekStart = date.plusDays(2), weekEnd = date.plusDays(8))
        val scheduled = client.call(caller) { it.getScheduledUserPlanningContext(signGrant(user, id(), window), window) }
        val manual = client.call(caller) { it.getUserPlanningContext(token(user), PlanningWindow(user, window.weekStart, window.weekEnd)) }
        assertThat(manual).isEqualTo(scheduled)
        assertThat(manual.days).hasSize(7).allMatch { it.targets == null }
        assertThat(manual.goal).isNull()
        assertThat(manual.goalRevision).isZero()
    }

    @Test fun healthWorkloadReadsVersionedProfileWithoutDietAndCannotWriteThroughLegacyCommands() {
        val user = id()
        val jwt = token(user)
        val client = UserPlanningClient(URI.create("http://127.0.0.1:$port"), allowLocalHttp = true)
        val query = com.cookie.user.client.generated.model.HealthProfileQuery(user, true)
        val caller = workload("health")
        assertThat(assertThrows<UserPlanningFailure> { client.call(caller) { it.getHealthProfile(query) } }.status).isEqualTo(409)
        val body = """{"version":1,"sex":"MALE","birthDate":"1990-01-01","heightCm":180,"activityLevel":"ACTIVE",
            "dietPreferences":["GLUTEN_FREE"],"allergies":["MILK"]}"""
        val minor = body.replace("1990-01-01", LocalDate.now(ZoneOffset.UTC).minusYears(13).toString())
        val denied = send("PATCH", "/v1/me/profile", jwt, minor, UUID.randomUUID())
        assertThat(denied.statusCode()).isEqualTo(403)
        assertThat(denied.body()).contains("MINIMUM_AGE")
        val saved = send("PATCH", "/v1/me/profile", jwt, body, UUID.randomUUID())
        assertThat(saved.statusCode()).withFailMessage(saved.body()).isEqualTo(200)
        assertThat(mapper.readTree(saved.body()).path("nextStep").asString()).isEqualTo("HEALTH_GOAL")
        val snapshot = client.call(caller) { it.getHealthProfile(query) }
        assertThat(snapshot.accountId).isEqualTo(user)
        assertThat(snapshot.profileVersion).isEqualTo(2L)
        assertThat(snapshot.activity).isEqualTo("ACTIVE")
        assertThat(snapshot.birthDate).isEqualTo(LocalDate.parse("1990-01-01"))
        assertThat(snapshot.heightCm).isEqualTo(180.0)
        assertThat(mapper.writeValueAsString(snapshot)).doesNotContain("MILK", "GLUTEN_FREE")
        val cooking = client.call(workload("recipe")) { it.getCookingRestrictions(jwt) }
        assertThat(cooking.allergies).containsExactly("MILK")
        assertThat(cooking.restrictions).containsExactly("GLUTEN_FREE")
        for (workload in listOf("recipe", "meal_planner")) {
            assertThat(assertThrows<UserPlanningFailure> {
                client.call(workload(workload)) { it.getHealthProfile(query) }
            }.status).isEqualTo(403)
        }
        val rejected = send("PUT", "/v1/me/goals/hydration", jwt, """{"targetMl":1500}""", UUID.randomUUID())
        assertThat(rejected.statusCode()).isEqualTo(409)
        assertThat(rejected.body()).contains("GOAL_MOVED_TO_HEALTH")
    }

    private fun activate(user:UUID) {
        val eventId=id()
        val event=mapOf("event_id" to eventId,"event_type" to "account.activated","event_version" to 1,
            "producer" to "identity","aggregate_type" to "account","aggregate_id" to user,"occurred_at" to Instant.now(),
            "payload" to mapOf("userId" to user,"accountMetadata" to mapOf("registeredWith" to "email")))
        Nats.connect("nats://${nats.host}:${nats.getMappedPort(4222)}").use { it.jetStream().publish("cookie.events.account.activated.v1",mapper.writeValueAsBytes(event)) }
        await().atMost(Duration.ofSeconds(15)).until {
            jdbc.queryForObject("SELECT count(*) FROM inbox_events WHERE event_id=?",Int::class.java,eventId)==1 &&
                jdbc.queryForObject("SELECT count(*) FROM profiles WHERE user_id=?",Int::class.java,user)==1
        }
    }
    @Test fun `existing Identity account can initialize after activation retention expired`() {
        val account=id()
        val response=send("GET","/v1/me/profile",token(account))
        assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(200)
        assertThat(mapper.readTree(response.body()).path("onboardingCompleted").booleanValue()).isFalse()
        assertThat(jdbc.queryForObject("SELECT count(*) FROM profiles WHERE user_id=?",Int::class.java,account)).isEqualTo(1)
    }
    @Test fun `verified users are isolated strict HTTP contract and real event publication`() {
        val a=id();val b=id();activate(a);activate(b)
        val jwt=token(a)
        assertThat(send("GET","/healthz").statusCode()).isEqualTo(200)
        assertThat(send("GET","/readyz").statusCode()).isEqualTo(200)
        assertThat(send("GET","/v1/healthz").statusCode()).isEqualTo(404)
        assertThat(send("GET","/v1/me/profile").statusCode()).isEqualTo(401)
        assertThat(send("GET","/v1/me/profile",token(a,"https://wrong.example")).statusCode()).isEqualTo(401)
        for(body in listOf("""{"version":1,"locale":123}""","""{"version":1,"locale":null}""","""{"version":1,"locale":"de"}""","""{"version":1,"locale":"en-US"}""","""{"version":1,"userId":"$b","locale":"en"}""", """{"version":1,"allergies":["MILK","MILK"]}""")) {
            assertThat(send("PATCH","/v1/me/profile",jwt,body,UUID.randomUUID()).statusCode()).isEqualTo(400)
        }
        val change="""{"version":1,"locale":"en","timezone":"Europe/Moscow"}"""
        val requestId=UUID.randomUUID()
        val first=send("PATCH","/v1/me/profile",jwt,change,requestId)
        assertThat(first.statusCode()).withFailMessage(first.body()).isEqualTo(200)
        assertThat(send("PATCH","/v1/me/profile",jwt,change,requestId).body()).isEqualTo(first.body())
        assertThat(mapper.readTree(send("GET","/v1/me/profile",token(b)).body()).path("locale").stringValue()).isEqualTo("ru")
        assertThat(send("PATCH","/v1/me/profile",jwt,change,UUID.randomUUID()).statusCode()).isEqualTo(409)
        val goal="""{"calories":2100,"proteinG":100,"fatG":70,"carbsG":230,"fiberG":25}"""
        assertThat(send("PUT","/v1/me/goals/current",jwt,goal,UUID.randomUUID()).statusCode()).isEqualTo(405)
        val current=send("GET","/v1/me/goals/current",token(b))
        assertThat(current.statusCode()).isEqualTo(200)
        assertThat(mapper.readTree(current.body()).path("outcome").asString()).isEqualTo("NO_CALORIE_GOAL")
        Nats.connect("nats://${nats.host}:${nats.getMappedPort(4222)}").use { connection ->
            val config=ConsumerConfiguration.builder().durable("user-test-observer").ackPolicy(AckPolicy.Explicit)
                .filterSubject("cookie.events.user.profile.updated.v1").build()
            connection.jetStreamManagement().addOrUpdateConsumer(UserBroker.STREAM,config)
            val subscription=connection.jetStream().subscribe(null,PullSubscribeOptions.bind(UserBroker.STREAM,"user-test-observer"))
            val received=mutableListOf<tools.jackson.databind.JsonNode>()
            await().atMost(Duration.ofSeconds(15)).until {
                subscription.fetch(20,Duration.ofMillis(200)).forEach { received.add(mapper.readTree(it.data));it.ack() }
                received.any { it.path("payload").path("userId").stringValue()==a.toString() && it.path("payload").path("locale").stringValue()=="en" }
            }
            val event=received.first { it.path("payload").path("userId").stringValue()==a.toString() && it.path("payload").path("locale").stringValue()=="en" }
            assertThat(event.path("aggregate_version").longValue()).isEqualTo(2)
            assertThat(event.path("producer").stringValue()).isEqualTo("user")
            val payload = event.path("payload")
            assertThat(payload.properties().map { it.key }).containsExactlyInAnyOrder(
                "userId", "changedFields", "timezone", "locale", "onboardingCompleted",
                "baseline", "sourceSeq", "goalRevision", "hasAcceptedGoal",
            )
            assertThat(payload.path("baseline").booleanValue()).isFalse()
            assertThat(payload.path("sourceSeq").longValue()).isEqualTo(2L)
            assertThat(payload.path("goalRevision").longValue()).isZero()
            assertThat(payload.path("hasAcceptedGoal").booleanValue()).isFalse()
        }
    }
    @Test fun `cheat day rejects numerical overrides`() {
        val jwt=token(id())
        val response=send("POST", "/v1/me/cheat-days", jwt,
            """{"localDate":"2026-10-23","calories":2000}""", UUID.randomUUID())
        assertThat(response.statusCode()).isEqualTo(400)
    }

    @Test fun `cheat day dates outside the Progress range leave the next sequence available`() {
        val user = id()
        activate(user)
        val jwt = token(user)
        val path = "/v1/me/cheat-days"
        fun create(date: String) = send("POST", path, jwt, """{"localDate":"$date"}""", UUID.randomUUID())
        for (date in listOf("0000-12-31", "+10000-01-01", "2026-02-30", "2026-03-10T00:00:00")) {
            assertThat(create(date).statusCode()).describedAs(date).isEqualTo(400)
        }
        for (month in listOf("0000-12", "2026-1", "2026-13", "2026-01&month=2026-02")) {
            assertThat(send("GET", "$path?month=$month", jwt).statusCode()).describedAs(month).isEqualTo(400)
        }
        val boundaryDates = listOf("0001-01-01", "9999-12-31")
        for (date in boundaryDates) {
            val response = create(date)
            assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(if (date == boundaryDates.first()) 409 else 201)
        }
        val facts = jdbc.query(
            "SELECT source_seq, envelope->'payload'->>'localDate' FROM progress_source_facts WHERE user_id=? ORDER BY source_seq",
            { row, _ -> row.getLong(1) to row.getString(2) }, user,
        )
        // Account activation is the first fact.
        assertThat(facts).containsExactly(1L to null, 2L to boundaryDates.last())
    }
    @Test fun `consumer recovers from replaced connection and invalid event quarantine does not block healthy event`() {
        val before=jdbc.queryForObject("SELECT count(*) FROM message_quarantine",Long::class.java)!!
        context.getBean(UserBroker::class.java).close()
        context.getBean(UserBroker::class.java).connection()
        Nats.connect("nats://${nats.host}:${nats.getMappedPort(4222)}").use {
            it.jetStream().publish("cookie.events.account.activated.v1","{broken-json-${id()}".toByteArray())
        }
        val user=id();activate(user)
        await().atMost(Duration.ofSeconds(10)).until { jdbc.queryForObject("SELECT count(*) FROM message_quarantine",Long::class.java)==before+1 }
        assertThat(send("GET","/v1/me/profile",token(user)).statusCode()).isEqualTo(200)
    }
    @Test fun `broker deletion commits erasure before stale token and late activation are rejected`() {
        val user=id();activate(user);val jwt=token(user);val eventId=id()
        val event=mapOf("event_id" to eventId,"event_type" to "account.deletion.requested","event_version" to 1,
            "producer" to "identity","aggregate_type" to "account","aggregate_id" to user,"occurred_at" to Instant.now(),
            "payload" to mapOf("accountId" to user,"deletionRequestId" to id(),"requestedAt" to Instant.now()))
        Nats.connect("nats://${nats.host}:${nats.getMappedPort(4222)}").use {
            it.jetStream().publish("cookie.events.account.deletion.requested.v1",mapper.writeValueAsBytes(event))
        }
        await().atMost(Duration.ofSeconds(15)).until { jdbc.queryForObject("SELECT count(*) FROM inbox_events WHERE event_id=?",Int::class.java,eventId)==1 }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM profiles WHERE user_id=?",Int::class.java,user)).isZero()
        assertThat(send("GET","/v1/me/profile",jwt).statusCode()).isEqualTo(403)
        val lateId=id()
        val late=mapOf("event_id" to lateId,"event_type" to "account.activated","event_version" to 1,
            "producer" to "identity","aggregate_type" to "account","aggregate_id" to user,"occurred_at" to Instant.now(),
            "payload" to mapOf("userId" to user,"accountMetadata" to emptyMap<String,String>()))
        Nats.connect("nats://${nats.host}:${nats.getMappedPort(4222)}").use {
            it.jetStream().publish("cookie.events.account.activated.v1",mapper.writeValueAsBytes(late))
        }
        await().atMost(Duration.ofSeconds(15)).until { jdbc.queryForObject("SELECT count(*) FROM inbox_events WHERE event_id=?",Int::class.java,lateId)==1 }
        assertThat(send("GET","/v1/me/profile",jwt).statusCode()).isEqualTo(403)
    }
    @Test fun `broker unavailable leaves HTTP ready and durable outbox resumes`() {
        val user=id();activate(user)
        nats.dockerClient.pauseContainerCmd(nats.containerId).exec()
        try {
            val response=send("PATCH","/v1/me/profile",token(user),"""{"version":1,"locale":"en"}""",UUID.randomUUID())
            assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(200)
            assertThat(send("GET","/readyz").statusCode()).isEqualTo(200)
            assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE user_id=? AND aggregate_version=2 AND event_type NOT LIKE 'user.progress_%' AND published_at IS NULL",Int::class.java,user)).isEqualTo(1)
        } finally { nats.dockerClient.unpauseContainerCmd(nats.containerId).exec() }
        await().atMost(Duration.ofSeconds(30)).until { jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE user_id=? AND published_at IS NULL",Int::class.java,user)==0 }
    }
    @Test fun `actual User profile event updates Notification locale and preserves explicit settings`() {
        val account=id();activate(account);val jwt=token(account)
        jdbc.execute("CREATE DATABASE notification")
        val database=postgres.jdbcUrl.substringBeforeLast('/')+"/notification"
        val directory=java.nio.file.Files.createTempDirectory("cookie-user-notification-")
        val jar=requireNotNull(System.getProperty("cookie.test.notification-jar"))
        val javaBinary=java.nio.file.Path.of(System.getProperty("java.home"),"bin","java").toString()
        val migration=ProcessBuilder(javaBinary,"-Xmx192m","-jar",jar,"--cookie.notification.mode=migrate").apply {
            environment().putAll(mapOf("SPRING_FLYWAY_URL" to database,"SPRING_FLYWAY_USER" to postgres.username,"SPRING_FLYWAY_PASSWORD" to postgres.password))
            redirectErrorStream(true);redirectOutput(directory.resolve("migration.log").toFile())
        }.start()
        try {
            assertThat(migration.waitFor(30,java.util.concurrent.TimeUnit.SECONDS)).isTrue()
            assertThat(migration.exitValue()).withFailMessage(java.nio.file.Files.readString(directory.resolve("migration.log"))).isZero()
        } finally { if(migration.isAlive) migration.destroyForcibly() }
        val notifyPort=java.net.ServerSocket(0).use { it.localPort }
        val notification=ProcessBuilder(javaBinary,"-Xmx256m","-jar",jar).apply {
            environment().putAll(mapOf("SPRING_PROFILES_ACTIVE" to "test","PORT" to notifyPort.toString(),
                "COOKIE_NOTIFICATION_DATABASE_URL" to database,"COOKIE_NOTIFICATION_DATABASE_USER" to postgres.username,"COOKIE_NOTIFICATION_DATABASE_PASSWORD" to postgres.password,
                "COOKIE_IDENTITY_JWKS_URL" to "http://127.0.0.1:${jwks.address.port}/jwks",
                "COOKIE_NATS_URL" to "nats://${nats.host}:${nats.getMappedPort(4222)}",
                "COOKIE_NOTIFICATION_DELIVERY_ENABLED" to "false","COOKIE_NOTIFICATION_SCHEDULER_ENABLED" to "false"))
            redirectErrorStream(true);redirectOutput(directory.resolve("runtime.log").toFile())
        }.start()
        fun settings(method:String="GET",body:String?=null):HttpResponse<String> {
            val request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:$notifyPort/v1/notifications/settings"))
                .timeout(Duration.ofSeconds(3)).header("Authorization","Bearer $jwt").header("Content-Type","application/json")
                .method(method,body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody()).build()
            return http.send(request,HttpResponse.BodyHandlers.ofString())
        }
        try {
            await().atMost(Duration.ofSeconds(30)).ignoreExceptions().until { settings().statusCode()==200 }
            assertThat(send("PATCH","/v1/me/profile",jwt,"""{"version":1,"locale":"en","timezone":"Europe/Moscow"}""",UUID.randomUUID()).statusCode()).isEqualTo(200)
            await().atMost(Duration.ofSeconds(15)).until { mapper.readTree(settings().body()).path("locale").stringValue()=="en" }
            assertThat(settings("PATCH","""{"locale":"ru","timezone":"Asia/Tokyo"}""").statusCode()).isEqualTo(200)
            assertThat(send("PATCH","/v1/me/profile",jwt,"""{"version":2,"locale":"en"}""",UUID.randomUUID()).statusCode()).isEqualTo(200)
            val notifyDb=JdbcTemplate(DriverManagerDataSource(database,postgres.username,postgres.password))
            await().atMost(Duration.ofSeconds(15)).until { notifyDb.queryForObject("SELECT version FROM event_projections WHERE kind='PROFILE' AND user_id=?",Long::class.java,account)==3L }
            val current=mapper.readTree(settings().body())
            assertThat(current.path("locale").stringValue()).isEqualTo("ru")
            assertThat(current.path("timezone").stringValue()).isEqualTo("Asia/Tokyo")
        } finally { notification.destroy();if(!notification.waitFor(5,java.util.concurrent.TimeUnit.SECONDS)) notification.destroyForcibly() }
    }
    @Test fun `malformed HTTP parameters are client errors`() {
        val jwt = token(id())
        for (path in listOf("goals/history?limit=abc", "cheat-days?month=2026-13")) {
            val result = send("GET", "/v1/me/$path", jwt)
            assertThat(result.statusCode()).describedAs(path).isEqualTo(400)
            assertThat(result.body()).contains("INVALID_REQUEST")
        }
    }

    @Test fun `assessment status routes have been removed`() {
        val jwt = token(id())
        for (path in listOf("current", UUID.randomUUID().toString())) {
            assertThat(send("GET", "/v1/me/goal-attempts/$path", jwt).statusCode()).isEqualTo(404)
        }
    }

    @Test fun `oversized bodies return non-cacheable User errors`() {
        val result = send("PATCH", "/v1/me/profile", token(id()), " ".repeat(16385), UUID.randomUUID())
        assertThat(result.statusCode()).isEqualTo(413)
        assertThat(result.headers().firstValue("Cache-Control").orElse("")).contains("no-store")
        assertThat(mapper.readTree(result.body()).properties().map { it.key }).containsExactlyInAnyOrder("code", "message")
    }

    @Test fun `profile rejects heights outside exact decimal contract before binding to double`() {
        val jwt = token(id())
        for (height in listOf("300.00000000000000001", "29.99999999999999999", "175.510000000000001")) {
            val result = send("PATCH", "/v1/me/profile", jwt, """{"version":1,"heightCm":$height}""", UUID.randomUUID())
            assertThat(result.statusCode()).describedAs(height).isEqualTo(400)
        }
        val key = UUID.randomUUID()
        fun patch(value: String) = send("PATCH", "/v1/me/profile", jwt, """{"version":1,"heightCm":$value}""", key)
        val valid = patch("175.5100")
        assertThat(valid.statusCode()).isEqualTo(200)
        assertThat(patch("175.51").body()).isEqualTo(valid.body())
    }

    @Test fun `duplicate allergy fields cannot silently clear an allergy`() {
        val jwt = token(id())
        fun patch(body: String) = send("PATCH", "/v1/me/profile", jwt, body, UUID.randomUUID())
        assertThat(patch("""{"version":1,"allergies":["MILK"]}""").statusCode()).isEqualTo(200)
        assertThat(patch("""{"version":2,"allergies":["MILK"],"allergies":[]}""").statusCode()).isEqualTo(400)
        assertThat(patch("""{"version":2,"allergies":null}""").statusCode()).isEqualTo(400)
        val partial = patch("""{"version":2,"locale":"en"}""")
        assertThat(mapper.readTree(partial.body()).path("allergies").single().asString()).isEqualTo("MILK")
        assertThat(mapper.readTree(patch("""{"version":3,"allergies":[]}""").body()).path("allergies").size()).isZero()
    }

    @Test fun `only one canonical command key is allowed`() {
        val jwt = token(id())
        for (keys in listOf(listOf("1-1-4000-8000-1"), List(2) { UUID.randomUUID().toString() })) {
            val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/v1/me/goals/hydration"))
                .header("Authorization", "Bearer $jwt").header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("""{"targetMl":1500}"""))
            keys.forEach { request.header("Idempotency-Key", it) }
            assertThat(http.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(400)
        }
    }

    @Test fun expiredCheatDayAccessCannotCreateAfterWaitingForTheAccountLock() {
        val user = id()
        val key = UUID.randomUUID()
        val jwt = token(user)
        val tokens = context.getBean(IdentityTokens::class.java)
        val until = tokens.authenticate(jwt).validUntil
        val runtime = context.getBean(JdbcUserStore::class.java)
        // Advance only the access clock while a verified request is blocked in PostgreSQL.
        val now = AtomicReference(runtime.calendarNow())
        val store = JdbcUserStore(runtime.jdbc, runtime.transactions, mapper, Clock.systemUTC(), now::get)
        val request = MockHttpServletRequest("POST", "/v1/me/cheat-days").apply {
            addHeader("Authorization", "Bearer $jwt")
            addHeader("Idempotency-Key", key.toString())
        }
        val controller = ProfileController(UserService(store), tokens, request,
            context.getBean(GoalAcceptanceService::class.java), context.getBean(AcceptedGoalHistory::class.java), mapper)
        val call = requireNotNull(runtime.transactions.execute {
            runtime.lock(user)
            val pid = runtime.jdbc.queryForObject("SELECT pg_backend_pid()", Int::class.java)!!
            val pending = CompletableFuture.supplyAsync {
                controller.createCheatDay(key, CreateCheatDayInput(LocalDate.parse("9998-03-08")))
            }
            await().atMost(Duration.ofSeconds(3)).until {
                jdbc.queryForObject("""SELECT EXISTS(SELECT FROM pg_stat_activity
                    WHERE usename='user_app' AND ?=ANY(pg_blocking_pids(pid)))""", Boolean::class.java, pid) == true
            }
            now.set(until)
            pending
        })
        assertThatThrownBy { call.get(5, TimeUnit.SECONDS) }.hasRootCauseMessage("INVALID_ACCESS_TOKEN")
        for (table in listOf("profiles", "idempotency_commands", "override_changes", "progress_source_facts")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM $table WHERE user_id=?", Int::class.java, user))
                .describedAs(table).isZero()
        }
    }

    @Test fun threeCheatDaysPerMonthAreEnforcedByHttpAndSqlEvenAfterClosure() {
        val user = id()
        val jwt = token(user)
        val path = "/v1/me/cheat-days"
        val first = LocalDate.now(ZoneOffset.UTC).plusMonths(1).withDayOfMonth(10)
        val fourth = first.plusDays(3)
        fun create(date: LocalDate) = send("POST", path, jwt, """{"localDate":"$date"}""", UUID.randomUUID())
        fun assertMonth(count: Int) {
            val response = send("GET", "$path?month=${YearMonth.from(first)}", jwt)
            assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(200)
            val month = mapper.readTree(response.body())
            assertThat(month.path("limit").intValue()).isEqualTo(3)
            assertThat(month.path("remaining").intValue()).isEqualTo(3 - count)
            assertThat(month.path("days").toList().map { it.path("localDate").stringValue() })
                .isEqualTo((0 until count).map { first.plusDays(it.toLong()).toString() })
        }
        fun assertFull() {
            val rejected = create(fourth)
            assertThat(rejected.statusCode()).withFailMessage(rejected.body()).isEqualTo(409)
            assertThat(mapper.readTree(rejected.body()).path("code").stringValue()).isEqualTo("CHEAT_DAY_LIMIT_REACHED")
            assertMonth(3)
        }
        assertMonth(0)
        val created = (0..2).map { offset ->
            val response = create(first.plusDays(offset.toLong()))
            assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(201)
            assertMonth(offset + 1)
            mapper.readTree(response.body())
        }
        assertFull()

        // Advance the calendar deterministically for the close. A later HTTP call still sees the spent slot.
        val runtime = context.getBean(JdbcUserStore::class.java)
        val after = Clock.fixed(first.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)
        val closed = UserService(JdbcUserStore(runtime.jdbc, runtime.transactions, mapper, after, after::instant))
        val day = created.first()
        assertThatThrownBy {
            closed.deleteCheatDay(user, UUID.randomUUID(), UUID.fromString(day.path("id").stringValue()),
                day.path("revision").longValue(), Instant.MAX)
        }.hasMessage("DAY_CLOSED")
        assertThat(jdbc.queryForList("SELECT state FROM cheat_month_slots WHERE user_id=? ORDER BY override_date",
            String::class.java, user)).containsExactly("SPENT", "RESERVED", "RESERVED")
        assertFull()
        assertThatThrownBy { jdbc.update("""INSERT INTO daily_goal_overrides(id,user_id,local_date,unlimited_calories,type,slot_no)
            VALUES (?,?,?,true,'CHEAT_DAY',4)""", id(), user, fourth) }
            .isInstanceOf(org.springframework.dao.DataIntegrityViolationException::class.java)
        assertThatThrownBy { jdbc.update("""INSERT INTO cheat_month_slots(user_id,calendar_month,slot_no,state,version)
            VALUES (?,?,4,'AVAILABLE',1)""", user, first.withDayOfMonth(1)) }
            .isInstanceOf(org.springframework.dao.DataIntegrityViolationException::class.java)
    }

    @Test fun `monthly calendar includes future dates and guards retry ownership and revision`() {
        val user = id()
        val jwt = token(user)
        val other = token(id())
        val key = UUID.randomUUID()
        val path = "/v1/me/cheat-days"
        val body = """{"localDate":"9998-03-08"}"""
        val original = send("POST", path, jwt, body, key)
        assertThat(original.statusCode()).withFailMessage(original.body()).isEqualTo(201)
        assertThat(send("POST", path, jwt, body.replace("08", "09"), key).statusCode()).isEqualTo(409)
        assertThat(send("POST", path, jwt, body, key).body()).isEqualTo(original.body())
        assertThat(jdbc.queryForObject("SELECT count(*) FROM progress_source_facts WHERE user_id=?", Int::class.java, user)).isEqualTo(2)
        val day = mapper.readTree(original.body())
        val resource = "$path/${day.path("id").stringValue()}"
        val version = day.path("revision").longValue()
        val move = """{"targetDate":"9998-04-10","expectedRevision":$version}"""
        val moveKey = UUID.randomUUID()
        fun calendar(month: String, token: String = jwt) = mapper.readTree(send("GET", "$path?month=$month", token).body())
        val march = calendar("9998-03")
        assertThat(march.path("month").stringValue()).isEqualTo("9998-03")
        assertThat(march.path("limit").intValue()).isEqualTo(3)
        assertThat(march.path("remaining").intValue()).isEqualTo(2)
        assertThat(march.path("days").toList()).containsExactly(day)
        assertThat(calendar("9998-03", other).path("days").toList()).isEmpty()
        assertThat(send("PATCH", resource, other, move, UUID.randomUUID()).statusCode()).isEqualTo(404)
        assertThat(send("DELETE", "$resource?expectedRevision=$version", other, key = UUID.randomUUID()).statusCode()).isEqualTo(404)
        val moved = send("PATCH", resource, jwt, move, moveKey)
        assertThat(moved.statusCode()).withFailMessage(moved.body()).isEqualTo(200)
        assertThat(send("PATCH", resource, jwt, move, moveKey).body()).isEqualTo(moved.body())
        assertThat(send("DELETE", "$resource?expectedRevision=$version", jwt, key = UUID.randomUUID()).statusCode()).isEqualTo(409)
        val movedDay = mapper.readTree(moved.body())
        assertThat(movedDay.path("id")).isEqualTo(day.path("id"))
        assertThat(calendar("9998-03").path("remaining").intValue()).isEqualTo(3)
        assertThat(calendar("9998-04").path("days").toList()).containsExactly(movedDay)
        val revision = movedDay.path("revision").longValue()
        assertThat(send("DELETE", "$resource?expectedRevision=$revision", jwt, key = UUID.randomUUID()).statusCode()).isEqualTo(204)
        assertThat(calendar("9998-04").path("remaining").intValue()).isEqualTo(3)
    }

    companion object {
        @Container @JvmStatic val postgres=PostgreSQLContainer("postgres:18-alpine").withCommand("postgres", "-c", "wal_level=logical")
        @Container @JvmStatic val nats=GenericContainer("nats:2.14-alpine").withExposedPorts(4222).withCommand("-js")
    }
}
