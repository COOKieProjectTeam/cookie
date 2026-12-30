package com.cookie.recipe

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.cookie.recipe.client.RecipePlanningClient
import com.cookie.recipe.client.generated.model.RecipePlanningScope
import com.cookie.recipe.client.generated.model.RecipeCandidateQuery
import com.cookie.recipe.client.generated.model.RecipePlanningCook
import com.cookie.recipe.client.generated.model.RecipeBatchQuery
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
                fun send(path: String, auth: String, delegated: String? = null, selection:String? = null): Int {
                    val request = HttpRequest.newBuilder(origin.resolve(path)).header("Authorization","Bearer $auth")
                    if (delegated!=null) request.header("X-Cookie-User-Token",delegated)
                    if (path.startsWith("/internal/")) request.POST(HttpRequest.BodyPublishers.ofString(
                        selection ?: """{"cookingSessionId":"$session"}""")).header("Content-Type","application/json")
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
                check(result.snapshotVersion==1 && result.portionPolicy==null)
                val metrics = context.getBean(io.micrometer.core.instrument.MeterRegistry::class.java)
                check(metrics.get("cookie.recipe.workload.denied").counter().count()>=3)
                check(metrics.get("cookie.recipe.search.duration").timer().count()>=2)
                check(metrics.get("cookie.recipe.db.transaction.duration").timer().count()>0)
                val requests = metrics.get("cookie.recipe.http.requests").counters()
                check(requests.isNotEmpty() && requests.all { counter ->
                    counter.id.tags.none { tag -> tag.value.contains(user.toString()) || tag.value.contains(session.toString()) }
                })
                check(result.lines.size==3 && result.nutritionTotal.calories.toBigDecimal().signum()>0)
                val db=context.getBean(com.cookie.recipe.persistence.RecipeDatabase::class.java)
                for (catalogLock in listOf(false,true)) {
                    val response=db.transact {
                        if (catalogLock) db.jdbc.execute("SELECT pg_advisory_xact_lock(91,1)") else db.lock(user)
                        val input = if(catalogLock) tools.jackson.databind.json.JsonMapper.builder().findAndAddModules()
                            .build().writeValueAsString(mapOf("selection" to result.selection)) else null
                        val short=workloadToken("nutrition",lifetime=3)
                        val waiting=java.util.concurrent.CompletableFuture.supplyAsync { send(path,short,access,input) }
                        val end=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(8)
                        while (owner.queryForObject("""SELECT EXISTS(SELECT 1 FROM pg_locks waiter JOIN pg_locks holder
                            USING(database,classid,objid,objsubid) WHERE waiter.locktype='advisory'
                            AND NOT waiter.granted AND holder.granted AND holder.pid=?)""",Boolean::class.java,
                                db.jdbc.queryForObject("SELECT pg_backend_pid()",Int::class.java))!=true) {
                            check(System.nanoTime()<end && !waiting.isDone) { "request did not wait for account" }
                            Thread.sleep(15)
                        }
                        clock.advance(4)
                        waiting
                    }
                    check(response.get(10,java.util.concurrent.TimeUnit.SECONDS)==401) { "workload expired during lock, catalog=$catalogLock" }
                }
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

    fun planning(url: String, user: UUID, recipe: UUID, owner: org.springframework.jdbc.core.JdbcTemplate) {
        val signer = ECKeyGenerator(Curve.P_256).keyID("planning").generate()
        val planningPath = Files.createTempFile("recipe-planning-test", ".json")
        Files.writeString(planningPath, JWKSet(signer.toPublicJWK()).toString())
        val planner=PlannerProcess(workloadJwks,WORKLOAD_ISSUER,jwks.address.port)
        val plannerCredential=Files.createTempFile("planner-workload", ".txt")
        jwks.createContext("/planned-start") { exchange ->
            if (planner.failConfirmation()) {
                exchange.sendResponseHeaders(503,-1)
                exchange.close()
                return@createContext
            }
            val end=Instant.now().plusSeconds(30)
            val bytes="""{"validUntil":"$end"}""".toByteArray()
            exchange.sendResponseHeaders(200,bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        jwks.createContext("/internal/v1/planning/restrictions") { exchange ->
            val bytes="""{"accountId":"$user","planningRevision":1,"restrictions":[],"allergies":[],"excludedIngredientIds":[]}""".toByteArray()
            exchange.responseHeaders.set("Content-Type","application/json")
            exchange.sendResponseHeaders(200,bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        try {
            planner.start()

            SpringApplicationBuilder(RecipeApplication::class.java,ScenarioRights::class.java).profiles("test").run(
                "--server.port=0","--spring.datasource.url=$url","--spring.datasource.username=recipe_app",
                "--spring.datasource.password=test-only-runtime","--cookie.recipe.messaging-enabled=false",
                "--cookie.recipe.cursor-key="+UUID.randomUUID(),"--cookie.recipe.jwks-url=http://127.0.0.1:${jwks.address.port}/v1/auth/jwks",
                "--cookie.recipe.workload-issuer=$WORKLOAD_ISSUER","--cookie.recipe.workload-jwks-path=$workloadJwks",
                "--cookie.recipe.fixture-origin=http://127.0.0.1:"+jwks.address.port,
                "--cookie.recipe.fixture-credential-path=$plannerCredential",
                "--cookie.recipe.planner-origin="+planner.origin,"--cookie.recipe.planner-workload-path=$plannerCredential",
                "--cookie.recipe.user-origin=http://127.0.0.1:"+jwks.address.port,"--cookie.recipe.user-workload-path=$plannerCredential",
                "--cookie.recipe.planning-issuer=https://planning.example.test","--cookie.recipe.planning-jwks-path=$planningPath",
            ).use { context ->
                clock = context.getBean(ScenarioClock::class.java)
                val port = (context as WebServerApplicationContext).webServer!!.port
                val origin = URI.create("http://127.0.0.1:$port")
                val access = token(user)
                val client = RecipePlanningClient(origin, allowLocalHttp = true)
                val workload = workloadToken("meal_planner")
                val start = java.time.LocalDate.parse("2026-12-14")
                val scope = RecipePlanningScope(user, UUID.randomUUID(), UUID.randomUUID(), start, start.plusDays(6), 1)
                val input = RecipeCandidateQuery(scope,listOf("LUNCH"),emptyList(),emptyList(),emptyList())
                fun grant(operation: String): String {
                    val claims = JWTClaimsSet.Builder().subject(user.toString()).audience("recipe")
                        .issuer("https://planning.example.test").jwtID(UUID.randomUUID().toString())
                        .issueTime(Date.from(clock.instant())).expirationTime(Date.from(clock.instant().plusSeconds(120)))
                        .claim("azp","meal_planner").claim("grantId",UUID.randomUUID().toString()).claim("grantRevision",1L)
                        .claim("subscriptionPeriodId",UUID.randomUUID().toString())
                        .claim("scope",listOf("recipe.planning.$operation")).claim("jobId",scope.jobId.toString())
                        .claim("cycleId",scope.cycleId.toString()).claim("weekStart",start.toString())
                        .claim("weekEnd",scope.weekEnd.toString()).build()
                    return SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES256).keyID("planning")
                        .type(JOSEObjectType("planning-grant+jwt")).build(), claims).also { it.sign(ECDSASigner(signer)) }.serialize()
                }
                fun fails(expected: Int, block: () -> Unit) {
                    val error = runCatching { block() }.exceptionOrNull()
                    check(error is com.cookie.recipe.client.RecipeRemoteException && error.status == expected) { "Expected HTTP $expected, got $error" }
                }
                fails(403) { client.candidates(input, workload, access, false) }
                fails(403) { client.candidates(input, workload, grant("resolve"), true) }
                context.getBean(ScenarioRights::class.java).grants[user] = Instant.MAX
                fails(403) { client.candidates(input.copy(scope=scope.copy(accountId=UUID.randomUUID())),workload,access,false) }
                fails(400) { client.candidates(input.copy(allergies=listOf("milk")),workload,access,false) }
                val page = client.candidates(input,workload,access,false)
                val entry = page.items.single()
                check(entry.photoUrl == "https://photos.example.test/recipe/rice.webp")
                check(entry.profile.activeSeconds == 600 && entry.profile.totalSeconds == 1800)
                Files.writeString(plannerCredential,workloadToken("recipe","meal_planner"))
                planner.checkStart(user,origin,entry,access,owner,context.getBean(com.cookie.recipe.persistence.PlannedStarts::class.java))
                check(entry.selection.recipeId == recipe && entry.allocations.keys == setOf("2","3","4","5","6"))
                val policy = checkNotNull(entry.portionPolicy)
                check(policy.primaryUnit == "PLATE" && policy.defaultAmount == "1")
                check(policy.measures.single { it.unit == "G" }.unitsPerServing == "250")
                val snapshot = RecipeSnapshotClient(origin,true).resolve(
                    RecipeResolveInput(selection=entry.selection),workloadToken("nutrition"),access)
                check(snapshot.snapshotVersion == 2 && snapshot.portionPolicy == policy)
                val engine = io.ktor.client.engine.cio.CIO.create()
                try {
                    val mobile = com.cookie.mobile.generated.api.RecipesApi(baseUrl="$origin/v1", httpClientEngine=engine)
                    mobile.setBearerToken(access)
                    kotlinx.coroutines.runBlocking {
                        val details = com.cookie.mobile.recipeCall { mobile.getRecipe(recipe.toString()) }
                        val measures = checkNotNull(details.composition?.portionPolicy)
                        check(measures == details.variants?.single()?.portionPolicy)
                        check(measures.version == policy.version && measures.primaryUnit == policy.primaryUnit)
                        check(measures.defaultAmount == policy.defaultAmount && measures.planning.step == "0.5")
                        check(measures.measures.single { it.unit == "PLATE" }.inputStep == "0.25")
                    }
                } finally { engine.close() }
                check(client.candidates(input.copy(excludedIngredientIds=entry.ingredientIds),workload,access,false).items.isEmpty())
                val scheduled = client.candidates(input,workload,grant("candidates"),true)
                check(scheduled.items == page.items)
                val cook = RecipePlanningCook(recipe,1,entry.selectionDigest,entry.reviewDigest,4)
                val batch = RecipeBatchQuery(scope,page.revision,listOf(cook, cook.copy(reviewDigest="invalid")))
                val pins = com.cookie.recipe.client.generated.model.RecipePinQuery(scope,batch.cooks)
                check(client.pins(pins,workload,access).allowed == listOf(true,false))
                val result = client.resolve(batch,workload,access,false)
                check(result.items.first().composition?.requestedServings == 4) { result.items.first().errorCode ?: "Missing exact result" }
                check(result.items.first().allocations == entry.allocations)
                check(result.items.first().composition?.portionPolicy == policy)
                check(result.items.last().errorCode == "RECIPE_NOT_ELIGIBLE")
                check(client.resolve(batch,workload,grant("resolve"),true) == result)
                fails(400) { client.candidates(input.copy(cursor="tampered"),workload,access,false) }
                // Copy isolated, reviewed projection rows for keyset traversal. Only the owner can seed these.
                owner.update("""INSERT INTO recipes(id,editorial_key)
                    SELECT ('00000000-0000-4000-8000-'||lpad(n::text,12,'0'))::uuid,'page-'||n
                    FROM generate_series(1,202) AS n""")
                owner.update("""INSERT INTO recipe_versions(recipe_id,version_number,snapshot_schema_version,document,
                    document_hash,default_variant_id,published_by)
                    SELECT r.id,1,1,jsonb_set(jsonb_set(jsonb_set(v.document,'{recipeId}',to_jsonb(r.id)),
                    '{normalizedTitle}',to_jsonb(r.editorial_key)),'{metadata,title}',to_jsonb(r.editorial_key)),
                    v.document_hash,v.default_variant_id,v.published_by
                    FROM recipe_versions v CROSS JOIN recipes r
                    WHERE r.editorial_key LIKE 'page-%' AND v.recipe_id=? AND v.version_number=1""",recipe)
                owner.update("UPDATE recipes SET status='PUBLISHED',current_version=1 WHERE editorial_key LIKE 'page-%'")
                owner.update("""INSERT INTO recipe_planning_candidates
                    SELECT r.id,1,p.variant_id,p.preset_key,r.id::text,
                    jsonb_set(p.canonical_selection,'{recipeId}',to_jsonb(r.id)),
                    p.profile,jsonb_set(p.compact,'{title}',to_jsonb(r.editorial_key)),p.review_digest,p.ingredient_ids,p.algorithm
                    FROM recipe_planning_candidates p CROSS JOIN recipes r
                    WHERE r.editorial_key LIKE 'page-%' AND p.recipe_id=?""",recipe)
                val seen = mutableSetOf<UUID>()
                var next: String? = null
                do {
                    val part = client.candidates(input.copy(cursor=next),workload,access,false)
                    check(part.items.size <= 50 && part.items.all { seen.add(it.selection.recipeId) })
                    next = part.nextCursor
                } while (next != null)
                check(seen.size == 203)
                // The original title sorts after 202 other rows, beyond the 100-row scan budget.
                val search = input.copy(alternativeScope="plan:1:item:context")
                val byTitle = search.copy(titleContains="РИС   с ОвОЩ")
                val match = client.candidates(byTitle,workload,access,false)
                check(match.items == listOf(entry) && match.nextCursor == null)
                check(client.candidates(search.copy(titleContains="%"),workload,access,false).items.isEmpty())
                fails(400) { client.candidates(search,workload,grant("candidates"),true) }
                fails(400) { client.candidates(search.copy(titleContains="x".repeat(161)),workload,access,false) }
                val first = client.candidates(search,workload,access,false)
                val resume = search.copy(cursor=requireNotNull(first.nextCursor))
                val second = client.candidates(resume,workload,access,false)
                val third = client.candidates(search.copy(cursor=requireNotNull(second.nextCursor)),workload,access,false)
                val pages = listOf(first,second,third)
                check(pages.all { it.items.size == 15 })
                check(pages.flatMap { it.items }.map { it.selectionDigest }.distinct().size == 45)
                check(third.items.first().title == "page-31")
                fails(400) { client.candidates(resume.copy(titleContains="page"),workload,access,false) }
                fails(400) { client.candidates(resume.copy(alternativeScope="another-item"),workload,access,false) }
                val filtered = input.copy(excludedIngredientIds=entry.ingredientIds)
                val blank = client.candidates(filtered,workload,access,false)
                check(blank.items.isEmpty() && blank.nextCursor != null)
                check(client.candidates(filtered.copy(cursor=blank.nextCursor),workload,access,false).nextCursor != null)
                owner.update("""INSERT INTO recipe_account_state(account_id,preference_revision) VALUES (?,1)
                    ON CONFLICT(account_id) DO UPDATE SET preference_revision=recipe_account_state.preference_revision+1""", user)
                owner.update("INSERT INTO recipe_preferences(account_id,recipe_id,preference) VALUES (?,?,'DO_NOT_RECOMMEND')",user,recipe)
                fails(409) { client.candidates(filtered.copy(cursor=blank.nextCursor),workload,access,false) }
                fails(409) { client.candidates(resume,workload,access,false) }
                // Recommendation suppression does not revoke a user's manually selected configuration.
                val recommendation = input.copy(titleContains=entry.title)
                check(client.candidates(recommendation,workload,access,false).items.isEmpty())
                check(client.candidates(recommendation,workload,grant("candidates"),true).items.isEmpty())
                check(client.candidates(byTitle,workload,access,false).items.single().preference == "DO_NOT_RECOMMEND")
                val lookup = input.copy(explicitRecipeId=recipe)
                fails(400) { client.candidates(lookup,workload,grant("candidates"),true) }
                val explicit = client.candidates(lookup,workload,access,false)
                check(explicit.items.single() == entry.copy(preference="DO_NOT_RECOMMEND"))
                check(client.candidates(lookup.copy(excludedIngredientIds=entry.ingredientIds),workload,access,false).items.isEmpty())
                val resize = RecipeBatchQuery(scope,explicit.revision,listOf(cook.copy(requestedServings=2),cook.copy(recipeVersion=2)))
                val resized = client.resolve(resize,workload,access,false)
                check(resized.items.first().composition?.requestedServings == 2)
                check(resized.items.last().errorCode == "RECIPE_NOT_ELIGIBLE")
                check(client.resolve(resize,workload,grant("resolve"),true).items.all { it.errorCode == "RECIPE_NOT_ELIGIBLE" })
                val current = client.candidates(input,workload,access,false)
                owner.update("UPDATE catalog_state SET revision=revision+1")
                fails(409) { client.candidates(input.copy(cursor=current.nextCursor),workload,access,false) }
                fails(409) { client.resolve(batch,workload,access,false) }
                val changed = entry.ingredientIds.first()
                owner.update("UPDATE ingredients SET version=version+1 WHERE id=?",changed)
                owner.update("INSERT INTO ingredient_allergens(ingredient_id,allergen) VALUES (?,'MILK') ON CONFLICT DO NOTHING", changed)
                owner.update("UPDATE catalog_state SET revision=revision+1")
                val fresh = client.candidates(input.copy(allergies=listOf("MILK")),workload,access,false)
                check(fresh.items.isEmpty() && !fresh.catalogEmpty)
                check(client.candidates(lookup,workload,access,false).items.isEmpty())
                check(client.resolve(batch.copy(revision=fresh.revision),workload,access,false)
                    .items.all { it.errorCode == "RECIPE_NOT_ELIGIBLE" })
            }
        } finally {
            jwks.stop(0)
            Files.deleteIfExists(workloadJwks)
            planner.close()
            Files.deleteIfExists(plannerCredential)
            Files.deleteIfExists(planningPath)
        }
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
