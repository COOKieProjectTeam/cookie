package com.cookie.planning.fixture

import com.nimbusds.jose.*
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.*
import java.util.Date
import java.util.UUID

/** Dev-only issuer. The operator owns the manifest, not the caller. Re-read it at every use. */
class Fixture(private val manifest: Path, private val key: ECKey, private val clock: Clock) {
    private val mapper = JsonMapper.builder().build()
    private val audiences = mapOf(
        "user.planning.calendar" to "user", "user.planning.scheduled" to "user",
        "recipe.planning.candidates" to "recipe", "recipe.planning.resolve" to "recipe",
        "meal_planner.publish" to "meal_planner",
    )

    fun periods(): JsonNode = mapper.readTree(Files.readAllBytes(manifest)).also { require(it.isArray) }

    fun issue(request: JsonNode): String {
        val now = clock.instant()
        val account = request.path("accountId").asString()
        val period = periods().single { it.path("accountId").asString() == account }
        val end = Instant.parse(period.path("validUntil").asString())
        require(period.path("active").booleanValue() && Instant.parse(period.path("validFrom").asString()) <= now && now < end)
        require(period.path("revision").longValue() > 0 && period.path("revision") == request.path("revision"))
        val scope = request.path("scope").asString()
        val audience = audiences.getValue(scope)
        val claims = JWTClaimsSet.Builder().subject(account).audience(audience).issuer("https://planning.fixture.test")
            .jwtID(UUID.randomUUID().toString()).issueTime(Date.from(now))
            .expirationTime(Date.from(minOf(now.plusSeconds(240), end)))
            .claim("azp", "meal_planner").claim("scope", listOf(scope))
            .claim("grantRevision", period.path("revision").longValue())
            .claim("subscriptionPeriodId", period.path("subscriptionPeriodId").asString())
        if (scope == "user.planning.calendar") {
            claims.claim("grantId", period.path("subscriptionPeriodId").asString())
        } else {
            val duty = period.path("assignments").single { it.path("jobId") == request.path("jobId") }
            val start = LocalDate.parse(duty.path("weekStart").asString())
            require(start.plusDays(6) == LocalDate.parse(duty.path("weekEnd").asString()))
            for (field in listOf("jobId","cycleId","weekStart","weekEnd","grantId"))
                claims.claim(field, duty.path(field).asString())
        }
        val header = JWSHeader.Builder(JWSAlgorithm.ES256).keyID(key.keyID).type(JOSEObjectType("planning-grant+jwt")).build()
        return SignedJWT(header, claims.build()).also { it.sign(ECDSASigner(key)) }.serialize()
    }
}

fun main() {
    check(System.getenv("SPRING_PROFILES_ACTIVE") in setOf("dev","test"))
    fun path(name: String) = Path.of(requireNotNull(System.getenv(name)))
    if (System.getenv("FIXTURE_MODE")=="workloads") {
        val key=ECKey.parse(Files.readString(path("FIXTURE_SIGNING_JWK")))
        check(key.isPrivate && !key.keyID.isNullOrBlank())
        val root=path("FIXTURE_OUTPUT")
        while(true) {
            for ((subject,targets) in mapOf("meal_planner" to listOf("user","recipe"),"recipe" to listOf("user","meal_planner"))) {
                val dir=root.resolve(subject)
                val now=Instant.now()
                for(target in targets) {
                    val header=JWSHeader.Builder(JWSAlgorithm.ES256).keyID(key.keyID).type(JOSEObjectType("workload+jwt")).build()
                    val claims=JWTClaimsSet.Builder().subject(subject).audience(target).issuer("https://workloads.fixture.test")
                        .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(240)))
                        .jwtID(UUID.randomUUID().toString()).build()
                    val temp=Files.createTempFile(dir,"rotation-",null)
                    Files.writeString(temp,SignedJWT(header,claims).also { it.sign(ECDSASigner(key)) }.serialize())
                    Files.move(temp,dir.resolve(target),java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                }
            }
            Thread.sleep(120_000L)
        }
    }
    val credential = Files.readString(path("FIXTURE_CREDENTIAL")).trim().also { require(it.length >= 32) }
    val recipeCredential=System.getenv("FIXTURE_RECIPE_CREDENTIAL")?.let {
        Files.readString(Path.of(it)).trim().also { secret -> require(secret.length>=32 && secret!=credential) }
    }
    val key = ECKey.parse(Files.readString(path("FIXTURE_SIGNING_JWK")))
    check(key.isPrivate && !key.keyID.isNullOrBlank())
    val service = Fixture(path("FIXTURE_MANIFEST"), key, Clock.systemUTC())
    val mapper = JsonMapper.builder().build()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", System.getenv("PORT")?.toInt() ?: 8099), 16)
    server.createContext("/") { exchange ->
        exchange.use { http ->
            val authorization = http.requestHeaders["Authorization"]?.singleOrNull().orEmpty()
            val expected=if (http.requestURI.path=="/planned-start") recipeCredential else credential
            if (expected==null || !MessageDigest.isEqual(authorization.toByteArray(), "Bearer $expected".toByteArray())) {
                http.sendResponseHeaders(401, -1)
                return@use
            }
            val reply = runCatching {
                val value: Any = when (http.requestMethod to http.requestURI.path) {
                    "POST" to "/planned-start" -> {
                        val body=http.requestBody.readNBytes(2049)
                        require(body.size<=2048)
                        val input=mapper.readTree(body)
                        val period=service.periods().single { it.path("accountId")==input.path("accountId") }
                        val until=Instant.parse(period.path("validUntil").asString())
                        val now=Instant.now()
                        require(period.path("subscriptionPeriodId")==input.path("periodId") && period.path("active").booleanValue()
                            && Instant.parse(period.path("validFrom").asString())<=now && now<until)
                        mapOf("validUntil" to minOf(until,now.plusSeconds(30)).toString())
                    }
                    "GET" to "/periods" -> service.periods()
                    "POST" to "/grant" -> {
                        val bytes = http.requestBody.readNBytes(4097)
                        require(bytes.size <= 4096)
                        mapOf("token" to service.issue(mapper.readTree(bytes)))
                    }
                    else -> error("unsupported")
                }
                mapper.writeValueAsBytes(value)
            }.getOrNull()
            if (reply == null) http.sendResponseHeaders(403, -1) else {
                http.responseHeaders.set("Cache-Control", "no-store")
                http.responseHeaders.set("Content-Type", "application/json")
                http.sendResponseHeaders(200, reply.size.toLong())
                http.responseBody.write(reply)
            }
        }
    }
    server.start()
}
