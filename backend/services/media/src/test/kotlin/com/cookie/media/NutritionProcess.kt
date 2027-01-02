package com.cookie.media

import org.awaitility.Awaitility.await
import org.flywaydb.core.Flyway
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Run the packaged service as its unprivileged role against a separate, disposable database. */
internal class NutritionProcess(
    private val stack: MediaTestStack,
    mediaOrigin: URI,
    identityJwks: String,
    workload: String,
    calendarWorkload: String,
) : AutoCloseable {
    private val database = "nutrition_" + UUID.randomUUID().toString().replace("-", "")
    private val url = stack.url.substringBeforeLast('/') + "/" + database
    private val source = DriverManagerDataSource(url, "owner", "test")
    val jdbc = JdbcTemplate(source)
    private val port = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1")).use { it.localPort }
    val origin: URI = URI.create("http://127.0.0.1:$port")
    private val credential = Files.createTempFile("nutrition-workload-", ".jwt")
    private val userToken = Files.createTempFile("nutrition-user-", ".jwt")
    private val calendar = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1",0),0)
    private val log = Files.createTempFile("nutrition-process-", ".log")
    private var process: Process? = null

    init {
        try {
            stack.owner.execute("CREATE DATABASE $database")
            if (stack.owner.queryForObject("SELECT count(*) FROM pg_roles WHERE rolname='nutrition_runtime'", Int::class.java) == 0) {
                stack.owner.execute("CREATE ROLE nutrition_runtime LOGIN PASSWORD 'runtime-test'")
            }
            Flyway.configure().dataSource(source).locations("filesystem:" + input("migrations")).load().migrate()
            jdbc.execute(Files.readString(Path.of(input("grants"))))
            setWorkload(workload)
            Files.writeString(userToken, calendarWorkload)
            calendar.createContext("/internal/v1/diary/calendar") { call ->
                call.use {
                    check(it.requestHeaders.getFirst("Authorization") == "Bearer $calendarWorkload")
                    val delegated = it.requestHeaders.getFirst("X-Cookie-User-Token")
                    val owner = com.nimbusds.jwt.SignedJWT.parse(delegated).jwtClaimsSet.subject
                    val now = java.time.Instant.now()
                    val day = now.atOffset(java.time.ZoneOffset.UTC).toLocalDate()
                    val body = """{"accountId":"$owner","observedAt":"$now","awaitingOpening":false,
                        "refreshAt":"${day.plusDays(1)}T00:00:00Z","days":[
                        {"localDate":"${day.minusDays(1)}","openedAt":"${day.minusDays(1)}T00:00:00Z","timezone":"UTC"},
                        {"localDate":"$day","openedAt":"${day}T00:00:00Z","timezone":"UTC"}]}""".toByteArray()
                    it.responseHeaders.add("Content-Type","application/json")
                    it.sendResponseHeaders(200,body.size.toLong())
                    it.responseBody.write(body)
                }
            }
            calendar.start()
            val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
            process = ProcessBuilder(java, "-Xmx256m", "-jar", input("jar")).apply {
                environment().apply {
                    keys.removeIf { it.startsWith("COOKIE_") || it.startsWith("SPRING_") }
                    put("SPRING_PROFILES_ACTIVE", "test")
                    put("SERVER_ADDRESS", "127.0.0.1")
                    put("PORT", port.toString())
                    put("COOKIE_NUTRITION_DATABASE_URL", url)
                    put("COOKIE_NUTRITION_DATABASE_USER", "nutrition_runtime")
                    put("COOKIE_NUTRITION_DATABASE_PASSWORD", "runtime-test")
                    put("COOKIE_NATS_URL", stack.natsUrl)
                    put("COOKIE_IDENTITY_JWKS_PATH", identityJwks)
                    put("COOKIE_NUTRITION_USER_ORIGIN", "http://127.0.0.1:${calendar.address.port}")
                    put("COOKIE_NUTRITION_USER_TOKEN_PATH", userToken.toString())
                    put("COOKIE_NUTRITION_MEDIA_ORIGIN", mediaOrigin.toString())
                    put("COOKIE_NUTRITION_MEDIA_WORKLOAD_TOKEN_PATH", credential.toString())
                }
                redirectErrorStream(true)
                redirectOutput(log.toFile())
            }.start()
            val ready = HttpRequest.newBuilder(origin.resolve("/readyz")).timeout(Duration.ofSeconds(2)).GET().build()
            HttpClient.newHttpClient().use { client ->
                await().atMost(Duration.ofSeconds(45)).until {
                    check(process!!.isAlive) { "Nutrition exited on startup: ${Files.readString(log)}" }
                    try {
                        client.send(ready, HttpResponse.BodyHandlers.discarding()).statusCode() == 200
                    } catch (_: IOException) {
                        false
                    }
                }
            }
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    private fun input(name: String) = requireNotNull(System.getProperty("cookie.test.nutrition-$name"))

    fun setWorkload(token: String) {
        Files.writeString(credential, token)
    }

    override fun close() {
        try {
            process?.let {
                it.destroy()
                if (!it.waitFor(5, TimeUnit.SECONDS)) {
                    it.destroyForcibly()
                    check(it.waitFor(5, TimeUnit.SECONDS))
                }
            }
            stack.owner.execute("DROP DATABASE IF EXISTS $database")
        } finally {
            calendar.stop(0)
            Files.deleteIfExists(userToken)
            Files.deleteIfExists(credential)
            Files.deleteIfExists(log)
        }
    }
}
