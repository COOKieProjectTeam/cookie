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
import java.util.Date
import java.util.UUID
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.context.WebServerApplicationContext

class RecipeInternalHttp {
    fun checkServer(url: String, user: UUID, session: UUID) {
        try {
            SpringApplicationBuilder(RecipeApplication::class.java).profiles("test").run(
                "--server.port=0","--spring.datasource.url=$url","--spring.datasource.username=recipe_app",
                "--spring.datasource.password=test-only-runtime","--cookie.recipe.messaging-enabled=false",
                "--cookie.recipe.cursor-key="+UUID.randomUUID(),"--cookie.recipe.jwks-url=http://127.0.0.1:${jwks.address.port}/v1/auth/jwks",
                "--cookie.recipe.workload-issuer=$WORKLOAD_ISSUER","--cookie.recipe.workload-jwks-path=$workloadJwks",
            ).use { context ->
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
                    return http.send(request.build(),HttpResponse.BodyHandlers.ofString()).statusCode()
                }
                check(send("/v1/ingredients/search?q=x",access)==200)
                check(send("/v1/recipes",access)==200)
                check(send("/v1/recipes",workload)==401)
                check(send("/operator/v1/ingredients",access)==404)
                val path = "/internal/v1/recipes/resolve"
                check(send(path,access,access)==401)
                check(send(path,workloadToken("nutrition","wrong"),access)==401)
                check(send(path,workloadToken("nutrition",lifetime=600),access)==401)
                check(send(path,workloadToken("mobile_bff"),access)==403)
                check(send(path,workload)==403)
                check(send(path,workload,workload)==403)
                check(send(path,workload,token(account()))==404)
                val client = RecipeSnapshotClient(origin,true)
                val result = client.resolve(RecipeResolveInput(cookingSessionId=session),workload,access)
                check(result.cookingSessionVersion==3L && result.basisYield.value=="5")
                check(result.lines.size==3 && result.nutritionTotal.calories.toBigDecimal().signum()>0)
            }
        } finally { jwks.stop(0) }
    }

    private fun account() = UUID.fromString("019a0000-0000-7000-8000-${UUID.randomUUID().toString().takeLast(12)}")

    private fun token(user: UUID): String {
        val now = Instant.now()
        return SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType("at+jwt")).keyID(identity.keyID).build(),
            JWTClaimsSet.Builder().issuer("https://api.cookie.app").audience("cookie-api").subject(user.toString())
                .issueTime(Date.from(now.minusSeconds(2))).expirationTime(Date.from(now.plusSeconds(120)))
                .jwtID(account().toString()).claim("sid", account().toString()).build(),
        ).apply { sign(ECDSASigner(identity)) }.serialize()
    }

    private fun workloadToken(subject: String, audience: String = "recipe", lifetime: Long = 120): String {
        val now = Instant.now()
        return SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType("workload+jwt")).keyID(workload.keyID).build(),
            JWTClaimsSet.Builder().issuer(WORKLOAD_ISSUER).audience(audience).subject(subject)
                .issueTime(Date.from(now.minusSeconds(2))).expirationTime(Date.from(now.plusSeconds(lifetime))).build(),
        ).apply { sign(ECDSASigner(workload)) }.serialize()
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
