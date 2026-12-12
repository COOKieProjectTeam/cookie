package com.cookie.recipe

import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.SignedJWT
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.containers.GenericContainer
import org.testcontainers.images.builder.Transferable
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.net.ServerSocket
import java.net.URI
import java.net.URLDecoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

@Tag("process-e2e")
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RecipeProcessE2eTest {
    private val root = Path.of(requireNotNull(System.getProperty("cookie.test.root")))
    private val mapper = JsonMapper.builder().findAndAddModules().build()
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
    private val processes = mutableMapOf<String, Process>()
    private val ports = mutableMapOf<String, Int>()
    private val recipeEnv = mapOf("COOKIE_RECIPE_CURSOR_KEY" to UUID.randomUUID().toString())
    private lateinit var work: Path

    @BeforeAll
    fun startServices(@TempDir directory: Path) {
        work = directory
        val services = listOf("identity", "notification", "recipe")
        for (service in services) provision(service)
        for (service in services) migrate(service)
        val emailKey = directory.resolve("email-private.jwk")
        start("identity", mapOf(
            "SPRING_FLYWAY_ENABLED" to "false",
            "COOKIE_DEV_NOTIFICATION_PRIVATE_KEY_OUTPUT_PATH" to emailKey.toString(),
        ))
        start("notification", mapOf(
            "COOKIE_NOTIFICATION_PRIVATE_KEY_PATH" to emailKey.toString(),
            "SPRING_DATA_REDIS_HOST" to redis.host,
            "SPRING_DATA_REDIS_PORT" to redis.getMappedPort(6379).toString(),
            "COOKIE_SMTP_HOST" to mailpit.host,
            "COOKIE_SMTP_PORT" to mailpit.getMappedPort(1025).toString(),
            "COOKIE_SMTP_STARTTLS_REQUIRED" to "false",
            "COOKIE_FCM_ENABLED" to "false",
        ))
        start("recipe",recipeEnv)
    }

    @AfterAll
    fun stopServices() {
        for (process in processes.values.reversed()) {
            process.destroy()
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
        }
    }

    private val python = if (System.getProperty("os.name").startsWith("Windows")) listOf("py","-3.13") else listOf("python3")
    private val ops get() = root.resolve("backend/services/recipe/ops")
    private val tls get() = work.resolve(".cache/recipe")
    private val passwords = listOf("editor-a","editor-b").associateWith { UUID.randomUUID().toString() }

    private fun provisionOperator(login: String, revoke: Boolean = false) {
        val name = "provision-$login"
        val process = launch("recipe",name,mapOf(
            "COOKIE_RECIPE_DATABASE_URL" to database("recipe"),"COOKIE_RECIPE_DATABASE_PASSWORD" to RUNTIME_PASSWORD),
            "--cookie.recipe.mode=provision-operator","--login=$login","--certificate="+tls.resolve("$login.pem"),
            if (revoke) "--revoke" else "--password-stdin")
        process.outputStream.bufferedWriter().use { if (!revoke) it.appendLine(passwords.getValue(login)) }
        check(process.waitFor(45,TimeUnit.SECONDS) && process.exitValue()==0) { Files.readString(work.resolve("$name.log")) }
        processes.remove(name)
    }

    private fun editor(action: String, vararg args: String, profile: String = "editor-a", expectedExit: Int = 0): JsonNode {
        val process = ProcessBuilder(python+listOf(ops.resolve("recipe-operator.py").toString(),action,"--profile",profile,
            "--password-stdin","--port",ports.getValue("operator").toString())+args).directory(work.toFile()).apply {
            environment()["PYTHONUTF8"]="1"
            redirectError(work.resolve("editor.log").toFile())
        }.start()
        process.outputStream.bufferedWriter().use { it.appendLine(passwords.getValue(profile)) }
        val text = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
        check(process.waitFor(45,TimeUnit.SECONDS) && process.exitValue()==expectedExit) {
            Files.readString(work.resolve("editor.log")) + text.take(300)
        }
        return mapper.readTree(text)
    }

    private fun yogurtLifecycle(access: String) {
        fun read(path: String) = json(call("recipe","/v1/$path",access))
        val apple = read("ingredients/search?q=FruitTest").rows("items").single { it.text("name").startsWith("Яблоко") }
        val listing = read("recipes?ingredientIds=" + apple.text("ingredientId")).rows("items").single()
        check(listing.rows("matchedIngredientIds").isEmpty() && listing.rows("availableExtraIngredientIds").size==1)
        val path = "recipes/" + listing.text("recipeId")
        val card = read(path)
        val variant = card.rows("variants").single()
        val chosen = variant.rows("lines").single { it.id("ingredientId")==apple.id("ingredientId") }
        val choice = mapOf("choiceId" to chosen.id("choiceId"),"lineIds" to listOf(chosen.id("lineId")))
        val selection = mapper.document(listing.path("selection")) + ("choiceSelections" to listOf(choice))
        val input = mapOf("selection" to selection,"servings" to 3)
        val preview = json(call("recipe","/v1/$path/preview",access,"POST",input))
        check(preview.rows("steps").map { it.asString() }==listOf("Добавить Йогурт","Добавить Яблоко"))
        check(preview.rows("allergens").single().asString()=="MILK")
        check(preview.rows("lines").last().path("input").text("numerator")=="45")
        val started = call("recipe","/v1/$path/cooking-sessions",access,"POST",input,true)
        expect(started,201)
        val session = "cooking-sessions/" + mapper.readTree(started.body()).text("sessionId")
        check(read(session).path("composition")==preview)
        val step = call("recipe","/v1/$session/step",access,"PATCH",mapOf("version" to 1,"currentStepIndex" to 1),true)
        expect(step,200)
        val draft = editor("request","--method","PUT","--version","3","--path","recipes/yogurt-extra/draft",
            "--file",work.resolve("yogurt-v2.json").toString())
        val checked = editor("review","--path","yogurt-extra","--version",draft.text("editVersion"))
        val item = listOf("editorialKey","editVersion","reviewDigest").associateWith { checked.path(it) }
        val group = work.resolve("publish-v2.json")
        Files.writeString(group,mapper.writeValueAsString(mapOf("items" to listOf(item))))
        editor("publish","--review-file",group.toString())
        check(read(path).path("summary").path("recipeVersion").asInt()==2)
        check(read(session).path("currentStepIndex").asInt()==1)
        expect(call("recipe","/v1/$session/complete",access,"POST",mapOf("version" to 2),true),200)
        val pinned = read("cooking-history").rows("items").single()
        check(pinned.text("status")=="COMPLETED" && pinned.path("composition")==preview)
    }

    @Test
    fun editorialAndAccountLifecycle() {
        val access = registerAndLogin()
        val user = UUID.fromString(SignedJWT.parse(access).jwtClaimsSet.subject)
        check(json(call("recipe","/v1/recipes",access)).rows("items").isEmpty())
        val ca = ProcessBuilder(python+ops.resolve("dev-credentials.py").toString()).directory(work.toFile())
            .redirectErrorStream(true).redirectOutput(work.resolve("ca.log").toFile()).start()
        check(ca.waitFor(30,TimeUnit.SECONDS) && ca.exitValue()==0) { Files.readString(work.resolve("ca.log")) }
        passwords.keys.forEach { provisionOperator(it) }
        val port = ServerSocket(0).use { it.localPort }
        ports["operator"]=port
        launch("recipe","operator",mapOf(
            "COOKIE_RECIPE_MODE" to "operator","COOKIE_RECIPE_DATABASE_URL" to database("recipe"),
            "COOKIE_RECIPE_DATABASE_USER" to "recipe_operator","COOKIE_RECIPE_DATABASE_PASSWORD" to RUNTIME_PASSWORD,
            "PORT" to port.toString(),"SERVER_SSL_ENABLED" to "true","SERVER_SSL_CLIENT_AUTH" to "need",
            "SERVER_SSL_CERTIFICATE" to tls.resolve("server.pem").toUri().toString(),
            "SERVER_SSL_CERTIFICATE_PRIVATE_KEY" to tls.resolve("server.key").toUri().toString(),
            "SERVER_SSL_TRUST_CERTIFICATE" to tls.resolve("ca.pem").toUri().toString()))
        await().atMost(Duration.ofSeconds(60)).until {
            checkAlive()
            runCatching { java.net.Socket("127.0.0.1",port).close() }.isSuccess
        }
        val source = ops.resolve("../examples/batch-20.json").normalize()
        val partial = mapper.readTree(source.toFile())
        partial.rows("items").forEachIndexed { index, item ->
            val doc = item.path("document") as tools.jackson.databind.node.ObjectNode
            doc.put("editorialKey","partial-$index")
            if (index==5) doc.put("mealPrep","wrong-type")
        }
        val invalid = work.resolve("partial.json")
        Files.writeString(invalid,mapper.writeValueAsString(partial))
        val saved = editor("import","--file",invalid.toString(),profile="editor-b",expectedExit=2).rows("items")
        check(saved.count { it.text("status")=="SAVED" }==19 && saved[5].text("status")=="ERROR")
        val invalidOnly = work.resolve("invalid-only.json")
        Files.writeString(invalidOnly,mapper.writeValueAsString(mapOf("formatVersion" to 1,
            "items" to listOf(partial.rows("items")[5]))))
        val failed = editor("import","--file",invalidOnly.toString(),expectedExit=3)
        check(failed.has("batchId") && failed.rows("items").single().text("status")=="ERROR")
        val batch = editor("import","--file",source.toString())
        check(batch.rows("items").count { it.text("status")=="SAVED" }==20)
        val file = work.resolve("entry.json")
        val id = batch.text("batchId")
        batch.rows("requirements").forEachIndexed { index, item ->
            val spec = item.path("requirement")
            val ingredient = mapper.readTree(ops.resolve("../examples/rice.json").normalize().toFile()) as tools.jackson.databind.node.ObjectNode
            ingredient.put("editorialKey","ingredient-$index")
            for (field in listOf("name","baseUnit","state")) ingredient.put(field,spec.text(field))
            Files.writeString(file,mapper.writeValueAsString(mapOf("newIngredient" to ingredient)))
            editor("request","--method","PUT","--version","1","--path",
                "imports/$id/requirements/"+item.text("id"),"--file",file.toString(),profile="editor-b")
        }
        val entries = editor("report","--batch-id",id).rows("items")
        val reviews = entries.filter { it.path("current").asBoolean() }.map { item ->
            val reviewed = editor("review","--path",item.text("editorial_key"),"--version",item.text("edit_version"))
            listOf("editorialKey","editVersion","reviewDigest").associateWith { reviewed.path(it) }
        }
        Files.writeString(file,mapper.writeValueAsString(mapOf("items" to reviews)))
        val publicationKey = UUID.randomUUID().toString()
        repeat(2) { check(editor("publish","--review-file",file.toString(),"--key",publicationKey).rows("items").size==20) }
        db("recipe") { connection ->
            connection.createStatement().use { sql ->
                sql.executeQuery("""SELECT count(*),count(DISTINCT entity_id),count(DISTINCT request_id)
                    FROM editorial_audit WHERE entity_type='publication'""").use {
                    check(it.next() && it.getInt(1)==20 && it.getInt(2)==20 && it.getInt(3)==1)
                }
            }
        }
        val extra = ops.resolve("../src/test/editorial_acceptance.py").normalize()
        val acceptance = ProcessBuilder(python+listOf(extra.toString(),port.toString())).directory(work.toFile()).apply {
            environment()["PYTHONUTF8"]="1"
            redirectErrorStream(true)
            redirectOutput(work.resolve("acceptance.log").toFile())
        }.start()
        acceptance.outputStream.bufferedWriter().use { it.write(mapper.writeValueAsString(passwords)) }
        check(acceptance.waitFor(150,TimeUnit.SECONDS) && acceptance.exitValue()==0) {
            Files.readString(work.resolve("acceptance.log"))
        }
        editor("request","--method","GET","--path","ingredients?q=рис")
        provisionOperator("editor-b",true)
        check(editor("report","--batch-id",id,profile="editor-b",expectedExit=1).text("code")=="INVALID_OPERATOR")
        check(editor("report","--batch-id",id).rows("items").size==20)
        yogurtLifecycle(access)
        val catalog = json(call("recipe","/v1/recipes?q="+java.net.URLEncoder.encode("блюдо",Charsets.UTF_8),access)).rows("items")
        check(catalog.size==20)
        val page = json(call("recipe","/v1/recipes?limit=5",access))
        val cursor = page.text("nextCursor")
        check(cursor.length in 1..2048)
        val more = json(call("recipe","/v1/recipes?limit=5&cursor=$cursor",access))
        check((page.rows("items")+more.rows("items")).map { it.text("recipeId") }.distinct().size==10)
        expect(call("recipe","/v1/recipes?limit=5&cursor=$cursor-x",access),400)
        val locked = catalog.first { it.text("type")=="STANDARD" }
        val lockedPath = "/v1/recipes/"+locked.text("recipeId")
        val info = json(call("recipe",lockedPath,access))
        check(!info.has("composition") && !info.has("variants") && info.path("summary").has("nutritionPerServing"))
        for (suffix in listOf("preview","cooking-sessions")) {
            expect(call("recipe","$lockedPath/$suffix",access,"POST",
                mapOf("selection" to locked.path("selection"),"servings" to 1),true),403)
        }
        val chosen = catalog.first { it.text("type")=="BUILDER" }
        val path = "/v1/recipes/"+chosen.text("recipeId")+"/cooking-sessions"
        val invalidServings = call("recipe",path,access,"POST",mapOf("selection" to chosen.path("selection"),"servings" to 1.5),true)
        expect(invalidServings,400)
        val problem = mapper.readTree(invalidServings.body())
        check(problem.text("code")=="INVALID_SERVINGS")
        check(problem.text("requestId")==invalidServings.headers().firstValue("X-Request-Id").orElseThrow())
        expect(call("recipe",path,access,"POST",mapOf("selection" to chosen.path("selection"),
            "servings" to 3,"plannedCookId" to UUID.randomUUID()),true),400)
        val start = call("recipe",path,access,"POST",mapOf("selection" to chosen.path("selection"),"servings" to 3),true)
        expect(start,201)
        val session = mapper.readTree(start.body()).text("sessionId")
        expect(call("recipe","/v1/cooking-sessions/$session/complete",access,"POST",mapOf(
            "version" to 1,"actualYield" to mapOf("value" to "3","unit" to "SERVING")),true),200)
        // Stall the actual DELETE after inbox and tombstone insertion. The test owns this temporary
        // database and JVM. Killing it here must roll back both inserts and leave delivery unacked.
        db("recipe") { connection ->
            connection.autoCommit=false
            connection.createStatement().use { sql ->
                sql.execute("LOCK TABLE recipe_account_state IN ACCESS EXCLUSIVE MODE")
                expect(call("identity","/v1/auth/account-deletion-requests",access,"POST",
                    mapOf("currentPassword" to ACCOUNT_PASSWORD),true),202)
                await().atMost(Duration.ofSeconds(25)).until {
                    checkAlive()
                    sql.executeQuery("""SELECT EXISTS (SELECT FROM pg_locks
                        WHERE relation='recipe_account_state'::regclass AND NOT granted AND mode='RowExclusiveLock')""")
                        .use { it.next() && it.getBoolean(1) }
                }
                val worker = processes.getValue("recipe")
                check(worker.destroyForcibly().waitFor(10,TimeUnit.SECONDS))
                connection.rollback()
                for (table in listOf("inbox_events","account_tombstones"))
                    sql.executeQuery("SELECT count(*) FROM $table").use { check(it.next() && it.getInt(1)==0) }
                sql.executeQuery("SELECT count(*) FROM cooking_sessions WHERE account_id='$user'")
                    .use { check(it.next() && it.getInt(1)==2) }
            }
        }
        start("recipe",recipeEnv)
        eventually("tombstone applied before access JWT expires") {
            expect(call("recipe","/v1/recipes",access),404)
        }
        db("recipe") { connection ->
            connection.createStatement().use { sql ->
                for (table in listOf("recipe_commands","cooking_sessions","cooking_yield_revisions","recipe_account_state"))
                    sql.executeQuery("SELECT count(*) FROM $table WHERE account_id='$user'").use { check(it.next() && it.getInt(1)==0) }
                for (table in listOf("inbox_events","account_tombstones"))
                    sql.executeQuery("SELECT count(*) FROM $table").use { check(it.next() && it.getInt(1)==1) }
                sql.executeQuery("SELECT count(*) FROM recipe_versions").use { check(it.next() && it.getInt(1)==32) }
            }
        }
    }

    private fun registerAndLogin(): String {
        val attempt = UUID.randomUUID()
        val email = "recipe-$attempt@example.ru"
        val proof = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
        expect(call("identity", "/v1/auth/email/register", method = "POST", body = mapOf(
            "registrationAttemptId" to attempt, "email" to email, "password" to ACCOUNT_PASSWORD,
            "registrationProof" to proof, "locale" to "en",
        )), 202)
        fun mail(path: String) = json(request(URI("http://" + mailpit.host + ":" + mailpit.getMappedPort(8025) + path)))
        fun verificationMail() = mail("/api/v1/messages").path("messages").firstOrNull { row ->
            row.path("To").any { it.path("Address").stringValue() == email }
        }
        await().atMost(Duration.ofSeconds(60)).until { verificationMail() != null }
        val id = requireNotNull(verificationMail()).path("ID").stringValue()
        val message = mail("/api/v1/message/$id").path("Text").stringValue()
        val encodedToken = message.lineSequence().first { "#token=" in it }.substringAfter("#token=")
        expect(call("identity", "/v1/auth/email/verification/confirm", method = "POST", body = mapOf(
            "token" to URLDecoder.decode(encodedToken, StandardCharsets.UTF_8), "registrationProof" to proof,
        )), 204)
        return json(call("identity", "/v1/auth/email/login", method = "POST", body = mapOf(
            "email" to email, "password" to ACCOUNT_PASSWORD, "deviceId" to "recipe-e2e",
        ))).path("accessToken").stringValue()
    }

    private fun database(service: String) = postgres.jdbcUrl.substringBeforeLast('/') + "/" + service
    private fun runtimeRole(service: String) = service + "_app"
    private fun <T> db(service: String, action: (Connection) -> T): T =
        DriverManager.getConnection(database(service), postgres.username, postgres.password).use(action)

    private fun provision(service: String) {
        db("postgres") { connection ->
            connection.createStatement().use { sql ->
                sql.execute("CREATE DATABASE \"$service\"")
                sql.execute("REVOKE CONNECT ON DATABASE \"$service\" FROM PUBLIC")
                val roles = mutableListOf(runtimeRole(service))
                if (service == "recipe") roles += listOf("recipe_operator","recipe_provisioner")
                for (role in roles) {
                    val replication = if (role.endsWith("_replication")) "REPLICATION" else "NOREPLICATION"
                    sql.execute("CREATE ROLE $role LOGIN $replication PASSWORD '$RUNTIME_PASSWORD'")
                    sql.execute("GRANT CONNECT ON DATABASE \"$service\" TO $role")
                }
            }
        }
    }

    private fun migrate(service: String) {
        if (service == "identity") {
            val location = root.resolve("backend/services/$service/src/main/resources/db/migration")
            Flyway.configure().dataSource(database(service), postgres.username, postgres.password)
                .locations("filesystem:$location").load().migrate()
            if (service == "identity") db(service) { connection ->
                connection.createStatement().use {
                    it.execute("GRANT USAGE ON SCHEMA public TO identity_app")
                    it.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO identity_app")
                    it.execute("REVOKE ALL ON flyway_schema_history FROM identity_app")
                    it.execute("GRANT USAGE, SELECT, UPDATE ON ALL SEQUENCES IN SCHEMA public TO identity_app")
                }
            }
        } else {
            val name = "$service-migration"
            val process = launch(service, name, mapOf(
                "SPRING_FLYWAY_URL" to database(service), "SPRING_FLYWAY_USER" to postgres.username,
                "SPRING_FLYWAY_PASSWORD" to postgres.password,
            ), "--cookie.$service.mode=migrate")
            assertThat(process.waitFor(90, TimeUnit.SECONDS)).describedAs("$name timeout").isTrue()
            assertThat(process.exitValue()).withFailMessage("%s", Files.readString(work.resolve("$name.log"))).isZero()
            processes.remove(name)
        }
    }

    private fun start(service: String, additions: Map<String, String> = emptyMap()) {
        val port = ServerSocket(0).use { it.localPort }
        ports[service] = port
        val prefix = "COOKIE_" + service.uppercase() + "_"
        val env = mapOf(
            "SPRING_PROFILES_ACTIVE" to "test", "PORT" to port.toString(),
            prefix + "DATABASE_URL" to database(service), prefix + "DATABASE_USER" to runtimeRole(service),
            prefix + "DATABASE_PASSWORD" to RUNTIME_PASSWORD, "COOKIE_NATS_URL" to "nats://" + nats.host + ":" + nats.getMappedPort(4222),
            "COOKIE_IDENTITY_JWKS_URL" to "http://127.0.0.1:" + ports.getValue("identity") + "/v1/auth/jwks",
        )
        launch(service, service, env + additions)
        await().atMost(Duration.ofSeconds(90)).until {
            checkAlive()
            runCatching { call(service, "/readyz").statusCode() == 200 }.getOrDefault(false)
        }
    }

    private fun launch(service: String, name: String, env: Map<String, String>, vararg args: String): Process {
        val jar = requireNotNull(System.getProperty("cookie.test.$service-jar"))
        val command = listOf(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-Xmx192m", "-XX:ActiveProcessorCount=2", "-jar", jar) + args
        return ProcessBuilder(command).apply {
            environment().putAll(env)
            redirectErrorStream(true)
            redirectOutput(work.resolve("$name.log").toFile())
        }.start().also { processes[name] = it }
    }

    private fun checkAlive() {
        for ((name, process) in processes) check(process.isAlive) {
            "$name exited with code " + process.exitValue() + ". See " + work.resolve("$name.log")
        }
    }

    private fun eventually(description: String, assertion: () -> Unit) {
        await().alias(description).atMost(Duration.ofSeconds(75)).untilAsserted {
            checkAlive()
            assertion()
        }
    }

    private fun call(service: String, path: String, token: String? = null, method: String = "GET",
                     body: Any? = null, keyed: Boolean = false): HttpResponse<String> =
        request(URI("http://127.0.0.1:" + ports.getValue(service) + path), token, method, body, keyed)

    private fun request(uri: URI, token: String? = null, method: String = "GET", body: Any? = null,
                        keyed: Boolean = false): HttpResponse<String> {
        val content = body?.let { HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(it)) }
            ?: HttpRequest.BodyPublishers.noBody()
        val builder = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(12))
            .header("Content-Type", "application/json").method(method, content)
        token?.let { builder.header("Authorization", "Bearer $it") }
        if (keyed) builder.header("Idempotency-Key", UUID.randomUUID().toString())
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun json(response: HttpResponse<String>): JsonNode {
        expect(response, 200)
        return mapper.readTree(response.body())
    }

    private fun expect(response: HttpResponse<String>, status: Int) {
        assertThat(response.statusCode()).withFailMessage("%s %s returned %s, expected %s",
            response.request().method(), response.uri().path, response.statusCode(), status).isEqualTo(status)
    }

    companion object {
        private const val RUNTIME_PASSWORD = "recipe-local-runtime"
        private const val ACCOUNT_PASSWORD = "Recipe-Integration-Test-2026"
        @Container @JvmStatic val postgres = PostgreSQLContainer("postgres:18.6-alpine3.24")
            .withDatabaseName("postgres").withCommand("postgres", "-c", "wal_level=logical")
        @Container @JvmStatic val nats = TestService("nats:2.14.6-alpine3.22").withCommand("-js").withExposedPorts(4222)
        @Container @JvmStatic val redis = TestService("redis:8.2-alpine").withExposedPorts(6379)
        @Container @JvmStatic val mailpit = TestService("axllent/mailpit:v1.31.0").withExposedPorts(1025, 8025)
        class TestService(image: String) : GenericContainer<TestService>(image)
    }
}
