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
import java.util.HexFormat
import java.util.UUID

/** Dev-only issuer. The operator owns the manifest, not the caller. Re-read it at every use. */
class Fixture(private val manifest: Path, private val key: ECKey, private val clock: Clock) {
    private val mapper = JsonMapper.builder().build()
    private val audiences = mapOf(
        "user.planning.calendar" to "user", "user.planning.scheduled" to "user",
        "recipe.planning.candidates" to "recipe", "recipe.planning.resolve" to "recipe",
        "health.planning.scheduled" to "health",
        "meal_planner.publish" to "meal_planner",
    )

    private data class Binding(val account: UUID, val cycle: UUID, val grant: UUID, val start: LocalDate)
    private val bindings = mutableMapOf<UUID, Binding>()
    private val calendarFields = setOf("accountId", "subscriptionPeriodId", "revision", "scope")
    private val jobFields = calendarFields + setOf("jobId", "cycleId", "grantId", "weekStart", "weekEnd")
    private val accessFields = setOf("accountId", "subscriptionPeriodId", "revision", "status", "validFrom", "validUntil")

    private fun JsonNode.uuid(field: String): UUID {
        val raw = path(field).asString("")
        return UUID.fromString(raw).also { require(it.variant() == 2 && it.toString() == raw) }
    }

    private fun periods(bytes: ByteArray): JsonNode {
        val entries = mapper.readTree(bytes)
        require(entries.isArray)
        val accounts = mutableSetOf<UUID>()
        for (entry in entries) {
            require(entry.propertyNames().toSet() == accessFields)
            val account = entry.uuid("accountId")
            require(account.version() == 7 && accounts.add(account))
            entry.uuid("subscriptionPeriodId")
            require(entry.path("revision").let { it.isIntegralNumber && it.canConvertToLong() && it.longValue() > 0 })
            require(entry.path("status").asString() in setOf("ACTIVE", "EXPIRED", "REVOKED"))
            require(Instant.parse(entry.path("validFrom").asString()) < Instant.parse(entry.path("validUntil").asString()))
        }
        return entries
    }

    fun changes(after: String): Map<String, Any> {
        require(after.isEmpty() || after.matches(Regex("[0-9a-f]{64}")))
        val bytes = Files.readAllBytes(manifest)
        val cursor = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        return mapOf("cursor" to cursor, "changes" to if (cursor == after) mapper.createArrayNode() else periods(bytes))
    }

    private fun active(account: UUID, period: UUID, now: Instant): JsonNode {
        val entry = periods(Files.readAllBytes(manifest)).single { it.uuid("accountId") == account }
        require(entry.uuid("subscriptionPeriodId") == period && entry.path("status").asString() == "ACTIVE")
        require(Instant.parse(entry.path("validFrom").asString()) <= now && now < Instant.parse(entry.path("validUntil").asString()))
        return entry
    }

    fun plannedStart(input: JsonNode): Instant {
        val now = clock.instant()
        val entry = active(input.uuid("accountId"), input.uuid("periodId"), now)
        return minOf(Instant.parse(entry.path("validUntil").asString()), now.plusSeconds(30))
    }

    @Synchronized
    private fun bind(request: JsonNode, account: UUID, now: Instant) {
        val job = request.uuid("jobId")
        val start = LocalDate.parse(request.path("weekStart").asString())
        require(start.plusDays(6) == LocalDate.parse(request.path("weekEnd").asString()))
        val earliest = now.atOffset(ZoneOffset.ofHours(-12)).toLocalDate().plusDays(1)
        val latest = now.atOffset(ZoneOffset.ofHours(14)).toLocalDate().plusDays(3)
        require(start in earliest..latest)
        val binding = Binding(account, request.uuid("cycleId"), request.uuid("grantId"), start)
        val existing = bindings[job]
        if (existing != null) {
            require(existing == binding)
        } else {
            if (bindings.size >= 10_000) bindings.entries.removeIf { it.value.start < earliest }
            require(bindings.size < 10_000)
            bindings[job] = binding
        }
    }

    fun issue(request: JsonNode): String {
        val now = clock.instant()
        val account = request.uuid("accountId")
        val periodId = request.uuid("subscriptionPeriodId")
        val period = active(account, periodId, now)
        val end = Instant.parse(period.path("validUntil").asString())
        require(period.path("revision") == request.path("revision"))
        val scope = request.path("scope").asString()
        val audience = requireNotNull(audiences[scope])
        val calendar = scope == "user.planning.calendar"
        require(request.propertyNames().toSet() == if (calendar) calendarFields else jobFields)
        val claims = JWTClaimsSet.Builder().subject(account.toString()).audience(audience).issuer("https://planning.fixture.test")
            .jwtID(UUID.randomUUID().toString()).issueTime(Date.from(now))
            .expirationTime(Date.from(minOf(now.plusSeconds(240), end)))
            .claim("azp", "meal_planner").claim("scope", listOf(scope))
            .claim("grantRevision", period.path("revision").longValue())
            .claim("subscriptionPeriodId", periodId.toString())
        if (calendar) {
            claims.claim("grantId", periodId.toString())
        } else {
            bind(request, account, now)
            for (field in jobFields - calendarFields) claims.claim(field, request.path(field).asString())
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
            for ((subject,targets) in mapOf(
                "meal_planner" to listOf("user","health","recipe"),
                "recipe" to listOf("user","meal_planner"),
                "health" to listOf("user")
            )) {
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
    serve(service, credential, recipeCredential, System.getenv("PORT")?.toInt() ?: 8099)
}

internal fun serve(service: Fixture, credential: String, recipeCredential: String?, port: Int): HttpServer {
    val mapper = JsonMapper.builder().build()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", port), 16)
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
                        mapOf("validUntil" to service.plannedStart(input).toString())
                    }
                    "GET" to "/changes" -> {
                        val query = http.requestURI.rawQuery.orEmpty()
                        require(query.isEmpty() || query.startsWith("after="))
                        service.changes(query.removePrefix("after="))
                    }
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
    return server
}
