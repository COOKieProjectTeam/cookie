package com.cookie.recipe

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
import com.cookie.recipe.client.RecipeSnapshotClient
import com.cookie.recipe.client.generated.model.RecipeResolveInput
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Instant
import com.cookie.recipe.application.EntitlementProvider
import com.cookie.recipe.application.RecipeEntitlements
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import java.util.Date
import java.util.UUID
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.context.WebServerApplicationContext

class ScenarioClock : java.time.Clock() {
    @Volatile private var time = Instant.now()
    fun advance(seconds: Long) { time = time.plusSeconds(seconds) }
    override fun instant() = time
    override fun getZone() = java.time.ZoneOffset.UTC
    override fun withZone(zone: java.time.ZoneId) = fixed(time,zone)
}

// Registered only by this embedded server. Neither HTTP headers nor claims select a plan.
class ScenarioRights {
    val grants = java.util.concurrent.ConcurrentHashMap<UUID,Instant>()
    @Primary @Bean fun scenarioClock() = ScenarioClock()
    @Primary @Bean fun provider() = EntitlementProvider { id,_ -> RecipeEntitlements(grants[id]) }
}

class RecipeInternalHttp {
    private lateinit var clock: ScenarioClock

    fun checkServer(url: String, user: UUID, session: UUID, owner: org.springframework.jdbc.core.JdbcTemplate,
                    event: (UUID) -> ByteArray) {
        try {
            SpringApplicationBuilder(RecipeApplication::class.java,ScenarioRights::class.java).profiles("test").run(
                "--server.port=0","--spring.datasource.url=$url","--spring.datasource.username=recipe_app",
                "--spring.datasource.password=test-only-runtime","--cookie.recipe.messaging-enabled=false",
                "--cookie.recipe.cursor-key="+UUID.randomUUID(),"--cookie.recipe.jwks-url=http://127.0.0.1:${jwks.address.port}/v1/auth/jwks",
                "--cookie.recipe.workload-issuer=$WORKLOAD_ISSUER","--cookie.recipe.workload-jwks-path=$workloadJwks",
            ).use { context ->
                clock = context.getBean(ScenarioClock::class.java)
                val port = (context as WebServerApplicationContext).webServer!!.port
                val origin = URI.create("http://127.0.0.1:$port")
                val access = token(user)
                val workload = workloadToken("nutrition")
                val http = HttpClient.newHttpClient()
                fun send(path: String, auth: String, delegated: String? = null): Int {
                    val request = HttpRequest.newBuilder(origin.resolve(path)).header("Authorization","Bearer $auth")
                    if (delegated!=null) request.header("X-Cookie-User-Token",delegated)
                    if (path.startsWith("/internal/")) request.POST(HttpRequest.BodyPublishers.ofString(
                        """{"cookingSessionId":"$session"}""")).header("Content-Type","application/json")
                    val response = http.send(request.build(), HttpResponse.BodyHandlers.ofString())
                    if (response.statusCode() == 401) {
                        check(response.headers().allValues("WWW-Authenticate") == listOf("Bearer"))
                    }
                    return response.statusCode()
                }
                check(send("/v1/ingredients/search?q=x",access)==200)
                check(send("/v1/recipes",access)==200)
                val engine = io.ktor.client.engine.cio.CIO.create()
                try {
                    val mobile = com.cookie.mobile.generated.api.RecipesApi(baseUrl = "$origin/v1", httpClientEngine = engine)
                    mobile.setBearerToken(access)
                    kotlinx.coroutines.runBlocking {
                        val summary = com.cookie.mobile.recipeCall { mobile.listRecipes() }.items.single()
                        val changed = try {
                            com.cookie.mobile.recipeCall {
                                mobile.getRecipe(summary.recipeId, recipeVersion = summary.recipeVersion + 1)
                            }
                            error("Expected a stale recipe revision")
                        } catch (failure: com.cookie.mobile.RecipeRequestException) {
                            failure
                        }
                        check(changed.httpStatus == 409 && changed.currentVersion == summary.recipeVersion)
                        check(mobile.getCookingSession(session.toString()).body().sessionId == session.toString())
                    }
                } finally { engine.close() }
                check(send("/v1/recipes",workload)==401)
                check(send("/operator/v1/ingredients",access)==404)
                val path = "/internal/v1/recipes/resolve"
                check(send(path,access,access)==401)
                check(send(path,workloadToken("nutrition","wrong"),access)==401)
                check(send(path,workloadToken("nutrition",lifetime=600),access)==401)
                check(send(path,workloadToken("mobile_bff"),access)==403)
                check(send(path,access)==401)
                check(send(path,"invalid")==401)
                check(http.send(HttpRequest.newBuilder(origin.resolve(path))
                    .POST(HttpRequest.BodyPublishers.ofString("{}")).header("Content-Type","application/json")
                    .build(),HttpResponse.BodyHandlers.discarding()).statusCode()==401)
                check(send(path,workload)==403)
                check(send(path,workload,workload)==403)
                check(send(path,workload,token(account()))==404)
                for (bad in listOf(
                    token(user,issuer="https://invalid.example"),token(user,typ="JWT"),
                    token(user,audience="other"),token(user,expired=true),token(user,wrongKey=true),
                )) {
                    check(send("/v1/recipes",bad)==401)
                    check(send(path,workload,bad)==403)
                }
                for (bad in listOf(workloadToken("nutrition",issuer="https://invalid.example"),
                    workloadToken("nutrition",typ="at+jwt"),workloadToken("nutrition",wrongKey=true),
                    workloadToken("nutrition",expired=true))) check(send(path,bad,access)==401)
                val client = RecipeSnapshotClient(origin,true)
                val denied = org.junit.jupiter.api.assertThrows<com.cookie.recipe.client.RecipeRemoteException> {
                    client.resolve(RecipeResolveInput(cookingSessionId=session), workload, "invalid")
                }
                check(denied.status == 403 && denied.code == "RESOLVE_DENIED" && denied.requestId != null)
                val result = client.resolve(RecipeResolveInput(cookingSessionId=session),workload,access)
                check(result.cookingSessionVersion==3L && result.basisYield.value=="5")
                val metrics = context.getBean(io.micrometer.core.instrument.MeterRegistry::class.java)
                check(metrics.get("cookie.recipe.workload.denied").counter().count()>=3)
                check(metrics.get("cookie.recipe.search.duration").timer().count()>=2)
                check(metrics.get("cookie.recipe.db.transaction.duration").timer().count()>0)
                val requests = metrics.get("cookie.recipe.http.requests").counters()
                check(requests.isNotEmpty() && requests.all { counter ->
                    counter.id.tags.none { tag -> tag.value.contains(user.toString()) || tag.value.contains(session.toString()) }
                })
                check(result.lines.size==3 && result.nutritionTotal.calories.toBigDecimal().signum()>0)
                val scenarios = RecipeHttpScenarios(origin,http,owner,context.getBean(ScenarioRights::class.java),clock,
                    context.getBean(com.cookie.recipe.persistence.RecipeDatabase::class.java),
                    context.getBean(com.cookie.recipe.messaging.RecipeDeletion::class.java),event,
                    { id -> token(id,spoof=true) },workload)
                scenarios.accessAndHistory()
                scenarios.deletionRaces()
                val keys = Files.readString(workloadJwks)
                Files.writeString(workloadJwks,"{}")
                check(send(path,workload,access)==503)
                Files.writeString(workloadJwks,keys)
                jwks.stop(0)
                check(send("/v1/recipes",access)==200)
                clock.advance(301)
                check(send("/v1/recipes",token(user))==503)
                check(send(path,workloadToken("nutrition"),token(user))==503)
                check(send("/readyz",access)==503)
            }
        } finally { jwks.stop(0); Files.deleteIfExists(workloadJwks) }
    }

    private fun account() = UUID.fromString("019a0000-0000-7000-8000-${UUID.randomUUID().toString().takeLast(12)}")

    private fun token(user: UUID, issuer: String="https://api.cookie.app", typ: String="at+jwt",
                      audience: String="cookie-api", expired: Boolean=false, wrongKey: Boolean=false,
                      spoof: Boolean=false): String {
        val now = clock.instant().minusSeconds(if (expired) 600 else 0)
        return SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType(typ)).keyID(identity.keyID).build(),
            JWTClaimsSet.Builder().issuer(issuer).audience(audience).claim("isPro",spoof).subject(user.toString())
                .issueTime(Date.from(now.minusSeconds(2))).expirationTime(Date.from(now.plusSeconds(120)))
                .jwtID(account().toString()).claim("sid", account().toString()).build(),
        ).apply { sign(ECDSASigner(if (wrongKey) workload else identity)) }.serialize()
    }

    private fun workloadToken(subject: String, audience: String = "recipe", lifetime: Long = 120,
                              typ: String="workload+jwt", issuer: String=WORKLOAD_ISSUER,
                              expired: Boolean=false, wrongKey: Boolean=false): String {
        val now = clock.instant().minusSeconds(if (expired) 600 else 0)
        return SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType(typ)).keyID(workload.keyID).build(),
            JWTClaimsSet.Builder().issuer(issuer).audience(audience).subject(subject)
                .issueTime(Date.from(now.minusSeconds(2))).expirationTime(Date.from(now.plusSeconds(lifetime))).build(),
        ).apply { sign(ECDSASigner(if (wrongKey) identity else workload)) }.serialize()
    }

        private val identity = ECKeyGenerator(Curve.P_256).keyID("integration").keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.ES256).generate()
        private val WORKLOAD_ISSUER = "https://workload.example.test"
        private val workload = ECKeyGenerator(Curve.P_256).keyID("internal-integration").keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.ES256).generate()
        private val workloadJwks = Files.createTempFile("recipe-workload-jwks", ".json").also {
            Files.writeString(it, JWKSet(workload.toPublicJWK()).toString())
            it.toFile().deleteOnExit()
        }
        private val jwks = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/v1/auth/jwks") { exchange ->
                val body = JWKSet(identity.toPublicJWK()).toString().toByteArray()
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }

}
