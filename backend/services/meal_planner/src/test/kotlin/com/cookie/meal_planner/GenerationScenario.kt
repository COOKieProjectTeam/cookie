package com.cookie.meal_planner

import com.cookie.meal_planner.persistence.*
import com.cookie.meal_planner.messaging.AssignmentFacts
import com.cookie.meal_planner.messaging.InvalidMealPlannerEvent
import com.cookie.meal_planner.client.MealPlannerClient
import com.cookie.meal_planner.application.NutritionPlanningPort
import com.cookie.meal_planner.application.PlanningPeriod
import com.cookie.meal_planner.application.ProStatus
import com.cookie.meal_planner.integration.FixtureAccessFeed
import com.cookie.meal_planner.domain.DayFacts
import com.cookie.meal_planner.domain.Nutrition
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import java.util.concurrent.TimeUnit
import tools.jackson.databind.json.JsonMapper
import java.time.*
import java.util.UUID
import java.util.Date
import com.nimbusds.jose.*
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.*
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jwt.*
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.*
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.context.WebServerApplicationContext

import com.cookie.meal_planner.worker.GenerationWorker
import java.nio.file.Files
import java.nio.file.Path
import tools.jackson.databind.JsonNode

/** Real Planner HTTP and PostgreSQL. Neighbor HTTP fixtures verify paging, signed grants and exact re-resolution. */
class GenerationScenario(private val jdbcUrl: String,private val sql: JdbcTemplate,private val dir: Path,
    private val checkpoint: String = "default") {
    private val mapper = JsonMapper.builder().findAndAddModules().build()
    private val account=UUID.fromString("019a0000-0000-7000-8000-0000000000" + when (checkpoint) {
        "CONTEXT" -> "45"
        "PUBLISH" -> "46"
        "ROLLOVER" -> "47"
        "STORAGE" -> "48"
        "EXCLUSIONS" -> "49"
        "ZONE" -> "50"
        "WAITING" -> "51"
        "LARGE" -> "52"
        "INTERNAL" -> "53"
        "FRESH" -> "54"
        "TRAVEL" -> "55"
        "AUTH" -> "56"
        "FRACTION" -> "57"
        "KEY" -> "58"
        "TRACE" -> "59"
        "RECALC" -> "60"
        "PROFILE" -> "61"
        "PRESENTATION" -> "62"
        "BACKOFF" -> "63"
        "EXPIRY" -> "64"
        "CANCEL_REMOVE" -> "65"
        "CANCEL_RETRY" -> "66"
        "LATE_COMPLETION" -> "67"
        "STALE_COMPLETION" -> "71"
        "SHARED_LINKS" -> "72"
        "PURCHASE_TODAY" -> "68"
        "SKIP" -> "69"
        "GRID" -> "70"
        else -> "44"
    })
    private val internalKey=ECKeyGenerator(Curve.P_256).keyID("workload").generate()
    private val grantKey=ECKeyGenerator(Curve.P_256).keyID("planning").generate()
    private val key=ECKeyGenerator(Curve.P_256).keyID("identity").keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.ES256).generate()
    private val now=Instant.now()
    private val today=now.atZone(ZoneOffset.UTC).toLocalDate()
    private val start=today.plusDays(1)
    private val secret=UUID.randomUUID().toString()
    private val issued = java.util.concurrent.ConcurrentLinkedQueue<String>()
    @Volatile private var revoking = false
    @Volatile private var calendarOffline = false
    @Volatile private var missingProfile = checkpoint=="PROFILE"
    @Volatile private var contextOffline = false
    private val holdRequest = java.util.concurrent.atomic.AtomicBoolean()
    private val grantRequested = java.util.concurrent.CountDownLatch(1)
    private val resumeRequest = java.util.concurrent.CountDownLatch(1)
    private val expireBeforeCommit = java.util.concurrent.atomic.AtomicBoolean()
    private val initialPeriod=PlanningPeriod(account,UUID.randomUUID(),now,now.plusSeconds(345600),1,ProStatus.ACTIVE)
    private lateinit var feed: FixtureAccessFeed
    private val changeReads=java.util.concurrent.atomic.AtomicInteger()
    // The test observes the first locally scheduled job, including after process restart and erasure.
    private val job by lazy {
        requireNotNull(sql.queryForObject("""SELECT job_id FROM generation_jobs WHERE account_id=?
            AND week_index=0 AND kind IN ('INITIAL','RECOVERY')""",UUID::class.java,account))
    }
    private val manifest=dir.resolve("periods.json")
    private val fixture=com.cookie.planning.fixture.Fixture(manifest,grantKey,Clock.systemUTC())
    private val client=HttpClient.newHttpClient()
    private lateinit var base: String
    private val token=SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType("at+jwt")).keyID(key.keyID).build(),
        JWTClaimsSet.Builder().issuer("https://api.cookie.app").audience("cookie-api").subject(account.toString())
            .issueTime(Date.from(now.minusSeconds(1))).expirationTime(Date.from(now.plusSeconds(180)))
            .jwtID(account.toString()).claim("sid",account.toString()).build()
    ).apply { sign(ECDSASigner(key)) }.serialize()
    @Volatile private var calendar=mapOf("accountId" to account,"calendarRevision" to 3,"timezone" to "UTC",
        "openDay" to today.toString(),"openedAt" to today.atStartOfDay(ZoneOffset.UTC).toInstant().toString(),"closesAt" to start.atStartOfDay(ZoneOffset.UTC).toInstant().toString(),
        "nextTimezone" to "UTC","awaitingOpening" to false)
    @Volatile private var profileExclusions=List(if (checkpoint=="EXCLUSIONS") 256 else 0) { UUID.randomUUID() }
    @Volatile private var revisedGoal=false
    private val preferencesPath="/meal-planner/preferences"
    fun configureTemplate(vararg meals:String) {
        val prior=call(preferencesPath)
        val input=mapOf("expectedRevision" to prior.path("revision").longValue(),
            "mealTemplate" to meals.toList(),"batchCookingPreference" to "FRESH")
        val response=call(preferencesPath,input,method="PATCH")
        check(response.path("mealTemplate").toList().map { it.asString() }==meals.toList())
    }
    @Volatile private var changedSecondWeek=false
    @Volatile private var travel=false
    private val trace="00-11111111111111111111111111111111-2222222222222222-01"
    private val traced=java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var markerForWeek: ((LocalDate) -> Int)?=null
    @Volatile private var noGoalFrom:LocalDate?=null
    private fun context(start:LocalDate): Any {
        val markedDay=markerForWeek?.invoke(start) ?: this.markedDay
        val openDay=LocalDate.parse(calendar["openDay"].toString())
        val revision=if (changedSecondWeek && start!=this.start) 2 else 1
        val energy=if (checkpoint=="GRID") 250 else if (revisedGoal) 110 else if (checkpoint=="STORAGE" || checkpoint=="PRESENTATION") 200 else 100
        val range=mapOf("low" to energy,"center" to energy,"high" to energy,"kind" to "RANGE")
        val upper=mapOf("high" to 100,"kind" to "UPPER_LIMIT")
        val targets=mapOf("outcome" to "CALCULATED","effectiveFrom" to today.toString(),"revision" to 1,
            "calories" to range,"proteinG" to upper,"fatG" to upper,"carbsG" to upper)
        val cutoff=noGoalFrom
        val missingGoal=cutoff?.let {
            mapOf("outcome" to "NO_CALORIE_GOAL","revision" to 2,"effectiveFrom" to it)
        }
        val goalRevision=if(missingGoal==null) 1 else 2
        val planningRevision=revision+markerRevision-1
        val safety=mapOf("accountId" to account,"planningRevision" to planningRevision,"restrictions" to emptyList<String>(),
            "allergies" to (if(revision==2) listOf("MILK") else emptyList()),"excludedIngredientIds" to profileExclusions)
        return mapOf("accountId" to account,"profileVersion" to revision,"planningRevision" to planningRevision,"goalRevision" to goalRevision,
            "overrideRevision" to markerRevision,"contextDigest" to (if(revisedGoal) "v2" else "v1")+calendar["openDay"]+markerRevision+goalRevision,"onboardingCompleted" to true,"calendar" to calendar,
            "safety" to safety,"dietPreferences" to emptyList<String>(), "goal" to (missingGoal ?: targets),
            "days" to List(7) { i ->
                val date=start.plusDays(i.toLong())
                val state=when {
                    travel && i==2 -> "TRAVEL_SKIPPED"
                    date<openDay -> "CLOSED"
                    date==openDay && calendar["awaitingOpening"]==false -> "OPEN"
                    else -> "FUTURE"
                }
                // User shares the last effective goal and overrides earlier dates individually.
                val override=if (cutoff!=null && date<cutoff)
                    mapOf("targets" to targets) else emptyMap()
                override+mapOf("localDate" to date.toString(),"calendarState" to state,
                    "cheatDay" to (i==markedDay || (i==3 && extraFreeDay)),
                    "overrideRevision" to (if (i==markedDay) markerRevision else 0))
            })
    }

    private var diaryOffline=false
    private var pendingRemoval:UUID?=null
    private var pendingLinks=emptyMap<UUID,Int>()
    private var consumed=Nutrition.ZERO
    private val sharedLunch=checkpoint in setOf("FRACTION","CANCEL_REMOVE","CANCEL_RETRY","LATE_COMPLETION","STALE_COMPLETION","SHARED_LINKS","PURCHASE_TODAY")
    private val serving = mapOf("value" to "1","unit" to if (sharedLunch) "SERVING" else "PIECE")
    private fun nutrition(kcal:Int) = mapOf("calories" to kcal.toString(),"proteinG" to "1","fatG" to "1",
        "carbsG" to "1","fiberG" to "1")
    private val vectors = mapOf("2" to nutrition(50),"4" to nutrition(100)) +
        if(sharedLunch) mapOf("1" to nutrition(25),"3" to nutrition(75)) else emptyMap()
    private val ingredient=UUID.randomUUID()
    private val group=UUID.randomUUID()
    private val pieces=mapOf("version" to 1,"primaryUnit" to "PIECE","defaultAmount" to "3",
        "measures" to listOf(mapOf("unit" to "PIECE","unitsPerServing" to "1","inputStep" to "0.5")),
        "planning" to mapOf("min" to "2","max" to "6","step" to "1"))
    private val cards=List(if (sharedLunch) 32 else 16) { i ->
        val selection=mapOf("recipeId" to UUID.randomUUID(),"recipeVersion" to 1,"variantId" to UUID.randomUUID(),
            "excludedLineIds" to emptyList<String>(),"choiceSelections" to emptyList<String>(),"quantitySteps" to emptyList<String>())
        // Shared scenarios use one shared lunch, independent dinners and extra manual-only choices.
        val shared=sharedLunch && i==0
        val meals=when {
            checkpoint=="GRID" -> listOf(if(i<8) "LUNCH" else "DINNER")
            shared || (sharedLunch && i==31) -> listOf("LUNCH")
            sharedLunch && i<15 -> listOf("DINNER")
            else -> listOf("LUNCH","DINNER")
        }
        val policy=mapOf("allowed" to shared,"maxElapsedHours" to if (shared) 168 else 0,
            "storageMode" to if (shared) "REFRIGERATED" else "NONE",
            "conditions" to if (shared) listOf("Chill") else emptyList<String>(),
            "reheatingRequired" to false,"policyVersion" to 1,"reviewed" to true)
        val profile=mapOf("profileKey" to "verified","variantKey" to "standard","eligibleMealTypes" to meals,
            "difficulty" to "EASY","activeSeconds" to 60,"totalSeconds" to 60,"mealPrep" to false,"allergensReviewed" to true,
            "confirmedAllergens" to emptyList<String>(),"verifiedRestrictions" to emptyList<String>(),
            "dietStyles" to emptyList<String>(),"distributionPolicy" to policy)
        val quantities=when {
            checkpoint!="GRID" -> mapOf("allocations" to vectors)
            i<8 -> mapOf("portionPolicy" to pieces,"allocations" to (2..6).associate { (it*2).toString() to nutrition(50*it) })
            else -> mapOf("allocations" to mapOf("2" to nutrition(50)))
        }
        quantities+mapOf("title" to "Test card $i","photoUrl" to "https://images.example.test/photo.jpg","selection" to selection,"selectionDigest" to "card-$i","reviewDigest" to "review-$i",
            "profile" to profile,"baseServings" to 1,"serving" to serving,
            "ingredientIds" to listOf(ingredient),"preference" to "NONE","algorithm" to 1)
    }
    private fun candidatePage(query: JsonNode): Any {
        val explicit=query.path("explicitRecipeId").takeIf { it.isString }?.asString()
        val manual=query.hasNonNull("alternativeScope")
        val title=query.path("titleContains").takeIf { it.isString }?.asString().orEmpty()
        val visible=when {
            hideCurrent -> emptyList()
            !sharedLunch -> cards
            manual || explicit!=null -> cards.dropLast(1)+listOf(cards.last()+("preference" to "DO_NOT_RECOMMEND"))
            else -> cards.take(15).filter { shuffleDigest==null || it["selectionDigest"]==shuffleDigest }
        }.filter { card ->
            val selected=card["selection"] as Map<*,*>
            val meals=(card["profile"] as Map<*,*>)["eligibleMealTypes"] as List<*>
            (explicit==null || selected["recipeId"].toString()==explicit) &&
                query.path("mealTypes").any { it.asString() in meals } && card["title"].toString().contains(title,true)
        }
        val offset=query.path("cursor").takeIf { it.isString }?.asString()?.toInt() ?: 0
        val items=visible.drop(offset).take(if (manual) 15 else 50)
        val result=mapOf("revision" to "r1","catalogEmpty" to false,"items" to items)
        return if (offset+items.size<visible.size) result+("nextCursor" to (offset+items.size).toString()) else result
    }

    @Volatile private var alteredPolicy=false
    private fun batch(query: JsonNode): Any {
        val result=query.path("cooks").toList().map { item ->
            val count=item.path("requestedServings").intValue()
            val digest=item.path("selectionDigest").asString()
            val card=cards.single { it["selectionDigest"]==digest }
            val line=mapOf("lineId" to ingredient,"groupId" to group,"ingredientId" to ingredient,"profileId" to ingredient,
                "name" to "Example","state" to "RAW","input" to mapOf("numerator" to (100*count).toString(),
                    "denominator" to 1,"unit" to "G"),"nutritionPer100" to nutrition(50),
                "allergens" to emptyList<String>(),"sourceType" to "FIXED")
            mapOf("selectionDigest" to digest,"allocations" to card["allocations"],"composition" to mapOf(
                "portionPolicy" to if (alteredPolicy) pieces+("defaultAmount" to "4") else card["portionPolicy"],
                "selection" to card["selection"],"baseServings" to 1,"requestedServings" to count,
                "basisYield" to mapOf("value" to count.toString(),"unit" to serving.getValue("unit")),"serving" to serving,
                "groups" to listOf(mapOf("groupId" to group,"name" to "Main")),"lines" to listOf(line),
                "steps" to listOf("Example"),"allergens" to emptyList<String>(),"nutritionTotal" to nutrition(count*50)))
        }
        return mapOf("revision" to "r1","items" to result)
    }

    fun run(process: ((String)->Unit)?=null) {
        Files.writeString(dir.resolve("internal.json"),JWKSet(internalKey.toPublicJWK()).toString())
        Files.writeString(dir.resolve("grant.json"),JWKSet(grantKey.toPublicJWK()).toString())
        Files.writeString(dir.resolve("workload"),"synthetic-token")
        writePeriod(initialPeriod)
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val responses = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()
        server.executor = responses
        server.createContext("/") { exchange ->
            val path=exchange.requestURI.path
            if (exchange.requestHeaders.getFirst("traceparent")?.split('-')?.getOrNull(1)==trace.split('-')[1])
                traced.add(path.substringAfterLast('/'))
            var statusCode=200
            val result: Any=when {
                path=="/v1/auth/jwks" -> mapper.readTree(JWKSet(key.toPublicJWK()).toString())
                path=="/changes" -> {
                    changeReads.incrementAndGet()
                    fixture.changes(exchange.requestURI.rawQuery.orEmpty().removePrefix("after="))
                }
                path=="/grant" -> {
                    val request = mapper.readTree(exchange.requestBody)
                    if (request.path("scope").asString() == "meal_planner.publish" && holdRequest.compareAndSet(true,false)) {
                        grantRequested.countDown()
                        check(resumeRequest.await(8,java.util.concurrent.TimeUnit.SECONDS))
                    }
                    val signed = fixture.issue(request)
                    issued.add(signed)
                    // Commit the revocation after signature but before returning the token to the worker.
                    if (revoking && sql.queryForList("""SELECT job_id FROM generation_jobs WHERE account_id=?
                            AND state='RUNNING' AND phase=?""",account,checkpoint).isNotEmpty()) {
                        deliver(initialPeriod.copy(revision=2,status=ProStatus.REVOKED))
                        revoking=false
                    }
                    if (request.path("scope").asString() == "meal_planner.publish" &&
                        expireBeforeCommit.compareAndSet(true, false)) {
                        check(sql.update("""UPDATE generation_jobs SET lease_until=clock_timestamp()-interval '1 second'
                            WHERE job_id=? AND phase='PUBLISH' AND state='RUNNING'""",job) == 1)
                    }
                    mapOf("token" to signed)
                }
                (path.endsWith("/calendar") && calendarOffline) || (path.endsWith("/context") && contextOffline) -> {
                    statusCode=503
                    mapOf("code" to "UNAVAILABLE","message" to "Temporarily unavailable")
                }
                path.endsWith("/calendar") && missingProfile -> {
                    statusCode=409
                    mapOf("code" to "PROFILE_INCOMPLETE","message" to "No profile")
                }
                path.endsWith("/calendar") -> calendar
                path.endsWith("/context") -> context(LocalDate.parse(mapper.readTree(exchange.requestBody).path("weekStart").asString()))
                path.endsWith("/pins") -> mapOf("revision" to "r1","allowed" to
                    mapper.readTree(exchange.requestBody).path("cooks").toList().map { !revoked })
                path.endsWith("/candidates") -> candidatePage(mapper.readTree(exchange.requestBody))
                path.endsWith("/resolve") -> {
                    val query=mapper.readTree(exchange.requestBody)
                    if (checkpoint=="INTERNAL" || (checkpoint=="LARGE" && query.path("cooks").size()>5)) {
                        statusCode=500
                        mapOf("code" to if(checkpoint=="INTERNAL") "INTERNAL_ERROR" else "SNAPSHOT_TOO_LARGE",
                            "requestId" to UUID.randomUUID())
                    } else batch(query)
                }
                else -> error("Unexpected path $path")
            }
            val bytes=mapper.writeValueAsBytes(result)
            exchange.responseHeaders.set("Content-Type","application/json")
            exchange.sendResponseHeaders(statusCode,bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val origin="http://127.0.0.1:"+server.address.port
        val prefix="--cookie.meal-planner."
        try {
            if (process!=null) return process(origin)
            val app=SpringApplicationBuilder(MealPlannerApplication::class.java).profiles("test")
            if (checkpoint in setOf("RECALC","GRID","SKIP")) app.initializers(ApplicationContextInitializer<ConfigurableApplicationContext> { ctx ->
                val port=NutritionPlanningPort { user,date,ids,delegated ->
                    check(user==account && date==start && delegated==token && ids.isNotEmpty())
                    check(!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
                    if (diaryOffline) return@NutritionPlanningPort null
                    val counts=sql.queryForList("""SELECT plan_item_id FROM diary_fact_links WHERE account_id=? AND active""",
                        UUID::class.java,account).filterNotNull().filter { it in ids }.groupingBy { it }.eachCount()
                    val fresh=counts.filterKeys { it!=pendingRemoval }+pendingLinks
                    DayFacts(1,consumed,fresh.keys,consumed.toString(),fresh)
                }
                ctx.beanFactory.registerSingleton("testNutrition",port)
            })
            app.run(
                "--server.port=0","--spring.datasource.url=$jdbcUrl","--spring.datasource.username=meal_planner_app",
                "--spring.datasource.password=test-only-runtime",prefix+"messaging-enabled=false",
                prefix+"jwks-url=$origin/v1/auth/jwks",prefix+"fixture-origin=$origin",prefix+"fixture-credential=$secret",
                prefix+"user-origin=$origin",prefix+"recipe-origin=$origin",
                prefix+"user-workload-path="+dir.resolve("workload"),prefix+"recipe-workload-path="+dir.resolve("workload"),
                prefix+"workload-issuer=https://workers.test",prefix+"workload-jwks-path="+dir.resolve("internal.json"),
                prefix+"planning-jwks-path="+dir.resolve("grant.json"),prefix+"planning-issuer=https://planning.fixture.test"
            ).use { ctx ->
                base="http://127.0.0.1:"+(ctx as WebServerApplicationContext).webServer!!.port+"/v1"
                facts=ctx.getBean(AssignmentFacts::class.java)
                val worker=ctx.getBean(GenerationWorker::class.java)
                val scheduler=ctx.getBean(com.cookie.meal_planner.worker.PlanningScheduler::class.java)
                val periods=ctx.getBean(com.cookie.meal_planner.application.PlanningEntitlementProvider::class.java)
                feed=ctx.getBean(FixtureAccessFeed::class.java)
                feed.refresh()
                check(periods.period(account)==initialPeriod)
                schedule={
                    scheduler.schedulePeriod(requireNotNull(periods.period(account)))?.let { mapper.valueToTree<JsonNode>(it) }
                }
                if (checkpoint !in setOf("AUTH","ROLLOVER","PROFILE"))
                    configureTemplate("LUNCH","DINNER")
                when(checkpoint) {
                    "CONTEXT","PUBLISH" -> verifyRevocation(worker)
                    "STORAGE","EXCLUSIONS","ZONE" -> verifyWeekConstraints(worker)
                    "ROLLOVER" -> verifyNewerPeriod(ctx.getBean(GenerationJobs::class.java),ctx.getBean(MealPlannerDatabase::class.java))
                    "default" -> verify(worker)
                    else -> try { review(worker) } finally {
                        // Failed assertions must not leave a runnable job for the next case.
                        deliver(initialPeriod.copy(revision=10,status=ProStatus.REVOKED))
                        calendar(code=403)
                    }
                }
            }
        } finally {
            server.stop(0)
            responses.close()
        }
    }

    private fun call(path:String,body:Any?=null,code:Int=200,key:UUID=UUID.randomUUID(),method:String="POST"): JsonNode {
        val req=HttpRequest.newBuilder(URI.create(base+path)).header("Authorization","Bearer $token").timeout(Duration.ofSeconds(12))
            .header("traceparent",trace)
        if(body!=null) req.header("Idempotency-Key",key.toString()).header("Content-Type","application/json")
            .method(method,HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body)))
        val response=client.send(req.build(),HttpResponse.BodyHandlers.ofString())
        check(response.statusCode()==code) { path+" "+response.statusCode()+" "+response.body().take(240) }
        return mapper.readTree(response.body())
    }

    fun processCheckAndReturn(address:String,key:UUID):JsonNode {
        base="$address/v1"
        return call("$jobPath/notification",mapOf("enabled" to true),key=key,method="PUT")
    }

    private lateinit var schedule: () -> JsonNode?
    private fun generate()=requireNotNull(schedule())
    private fun calendar(from:LocalDate=start,to:LocalDate=start.plusDays(6),code:Int=200)=
        call("/meal-plans?from=$from&to=$to",code=code)
    private fun plan(id:String,code:Int=200):JsonNode {
        val response=calendar(to=start.plusDays(13),code=code)
        if(code!=200) return response
        check(response.path("recalculationAvailable").asBoolean()==(checkpoint in setOf("RECALC","GRID","SKIP")))
        return response.path("plans").single { it.path("week").path("planId").asString()==id }
    }

    fun processCheck(address:String,action:GenerationScenario.()->Unit) {
        base="$address/v1"
        action()
    }

    fun flags()=listOf("fixture-credential=$secret","user-workload-path="+dir.resolve("workload"),
        "recipe-workload-path="+dir.resolve("workload"),"workload-issuer=https://workers.test",
        "workload-jwks-path="+dir.resolve("internal.json"),"planning-jwks-path="+dir.resolve("grant.json"),
        "planning-issuer=https://planning.fixture.test")

    val owner get()=account
    val jobPath get()="/meal-plan-generations/$job"
    fun status(code:Int=200)=call(jobPath,code=code)
    fun optIn()=call("$jobPath/notification",mapOf("enabled" to true),method="PUT")

    private fun writePeriod(period:PlanningPeriod) {
        Files.write(manifest,mapper.writeValueAsBytes(listOf(mapOf("accountId" to period.accountId,
            "subscriptionPeriodId" to period.subscriptionPeriodId,"revision" to period.revision,
            "validFrom" to period.validFrom.toString(),"validUntil" to period.validUntil.toString(),
            "status" to period.status.name))))
    }

    private fun deliver(period:PlanningPeriod) {
        writePeriod(period)
        feed.refresh()
    }

    private fun verifyWeekConstraints(worker: GenerationWorker) {
        generate()
        worker.process(worker.claim()!!)
        val uri="/meal-plans/"+status().path("resultPlanId").asString()
        if (checkpoint=="EXCLUSIONS") {
            val ids=List(257) { UUID.randomUUID() }
            fun change(patch:Map<String,Any>,code:Int=200,key:UUID=UUID.randomUUID())=
                call(preferencesPath,patch,code,key,"PATCH")
            change(mapOf("expectedRevision" to 2,"avoidedIngredientIds" to ids),400)
            change(mapOf("expectedRevision" to 2,"mealTemplate" to listOf("LUNCH","LUNCH")),400)
            change(mapOf("expectedRevision" to 2,"mealTemplate" to listOf("LUNCH")),400)
            val key=UUID.randomUUID()
            val changes=mapOf("expectedRevision" to 2,"avoidedIngredientIds" to ids.take(256),
                "weekdayActiveMinutes" to 15,"preferredDifficulty" to "EASY")
            val updated=change(changes,key=key)
            check(updated.path("revision").longValue()==3L && change(changes,key=key)==updated)
            change(changes,409)
            change(changes+("weekdayActiveMinutes" to 16),409,key)
            val cleared=change(mapOf("expectedRevision" to 3,"resetFields" to listOf("preferredDifficulty","weekdayActiveMinutes")))
            check(!cleared.hasNonNull("preferredDifficulty") && !cleared.hasNonNull("weekdayActiveMinutes"))
            val published=plan(uri.substringAfterLast('/'))
            check(published.path("days").size()==7 && published.path("preferences").path("revision").longValue()==2L)
            check(published.path("freshness").asString()=="INPUT_CHANGED")
            return
        }
        fun item()=plan(uri.substringAfterLast('/')).path("days").first().path("items").first()
        val cook=item().path("plannedCookId").asString()
        val session=startCook(cook)
        sessionFact(cook,mapOf("accountId" to account,"sessionId" to session,"version" to 2,
            "status" to "COMPLETED","actualYield" to "1",
            "completedAt" to today.atTime(20,0).toInstant(ZoneOffset.UTC).toString()))
        if(checkpoint=="ZONE") {
            calendar=calendar+mapOf("openDay" to start.toString(),"openedAt" to start.atStartOfDay(ZoneOffset.UTC).toInstant().toString(),"nextTimezone" to "Asia/Yekaterinburg",
                "closesAt" to start.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toString())
        }
        val blocked=item()
        check(blocked.path("availability").asString()=="BLOCKED")
        check(!blocked.hasNonNull("suggestedServingCount")) { "Storage policy forbids the suggested resize" }
        if (checkpoint=="ZONE") {
            calendar=calendar+mapOf("timezone" to "Asia/Yekaterinburg","closesAt" to
                start.plusDays(1).atStartOfDay(ZoneId.of("Asia/Yekaterinburg")).toInstant().toString())
            val afterZoneChange = item()
            check(afterZoneChange.path("availability").asString()=="BLOCKED")
            check(!afterZoneChange.hasNonNull("suggestedServingCount")) { "Local midnight preceded actual opening" }
        }
    }

    private fun review(worker:GenerationWorker) {
        if (checkpoint=="BACKOFF") {
            generate()
            sql.update("UPDATE generation_jobs SET attempt_number=2 WHERE job_id=?",job)
            contextOffline=true
            worker.process(requireNotNull(worker.claim()))
            check(status().path("status").asString()=="FAILED" && status().path("retryable").asBoolean())
            val due=sql.queryForObject("SELECT check_after FROM subscription_periods WHERE account_id=?",
                java.sql.Timestamp::class.java,account)!!.toInstant()
            check(due>Instant.now() && due<=Instant.now().plusSeconds(300)) { "Temporary outage skipped next retry" }
            contextOffline=false
            check(generate().path("jobId").asString()!=job.toString())
            worker.process(requireNotNull(worker.claim()))
            check(calendar().path("plans").size()==1)
            return
        }
        if (checkpoint=="EXPIRY") {
            generate()
            // The provider emitted no terminal event. Time alone must fence both the API and worker.
            // End the period just after its start, independent of skew between DB and JVM clocks.
            sql.update("""UPDATE subscription_periods SET valid_until=valid_from + interval '1 microsecond',
                valid_until_submicro_ns=valid_from_submicro_ns
                WHERE account_id=?""",account)
            check(worker.claim()==null)
            calendar(code=403)
            check(sql.queryForObject("SELECT attempt_number FROM generation_jobs WHERE job_id=?",
                Int::class.java,job)==0)
            deliver(initialPeriod.copy(revision=2,validUntil=now.plusSeconds(864000)))
            worker.process(requireNotNull(worker.claim()))
            check(status().path("status").asString()=="COMPLETED")
            return
        }
        if (checkpoint=="PROFILE") {
            calendarOffline=true
            val outage=runCatching { schedule() }.exceptionOrNull()
            check((outage as? MealPlannerFailure)?.code=="DEPENDENCY_UNAVAILABLE")
            check(calendar().path("missingDays").all { it.path("reason").asString()=="NO_PLAN" }) {
                "User outage misreported as an incomplete profile"
            }
            calendarOffline=false
            repeat(2) { check(schedule()==null) }
            val response=calendar()
            check(response.path("jobs").isEmpty && response.path("missingDays").size()==7)
            check(response.path("missingDays").all { it.path("reason").asString()=="PROFILE_INCOMPLETE" })
            missingProfile=false
            contextOffline=true
            val contextOutage=runCatching { schedule() }.exceptionOrNull()
            check((contextOutage as? MealPlannerFailure)?.code=="DEPENDENCY_UNAVAILABLE")
            check(calendar().path("missingDays").all { it.path("reason").asString()=="NO_PLAN" })
            contextOffline=false
            check(schedule()!=null)
            return
        }
        if (checkpoint=="AUTH") {
            val path="planned-cooks/${UUID.randomUUID()}"
            read(path,401,caller="")
            read(path,403,userToken=null)
            read(path,403,caller="nutrition")
            read(path,403,userToken="invalid")
            read(path,403,duplicate=true)
            read(path,403,owner=UUID.randomUUID())
            read(path,404)
            return
        }
        if (checkpoint=="KEY") {
            val key=UUID.randomUUID()
            val request=HttpRequest.newBuilder(URI.create("$base/meal-plan-generations/${UUID.randomUUID()}/notification"))
                .header("Authorization","Bearer $token").header("Content-Type","application/json")
                .header("Idempotency-Key",key.toString()).header("Idempotency-Key",UUID.randomUUID().toString())
                .PUT(HttpRequest.BodyPublishers.ofString("""{"enabled":true}""")).build()
            check(client.send(request,HttpResponse.BodyHandlers.discarding()).statusCode()==400)
            check(sql.queryForList("SELECT job_id FROM generation_jobs WHERE account_id=?",account).isEmpty())
            generate()
            fun notify(enabled:Boolean,code:Int=200)=call("$jobPath/notification",mapOf("enabled" to enabled),code,key,"PUT")
            val requests=List(4) { java.util.concurrent.CompletableFuture.supplyAsync { notify(true) } }
            val first=requests.first().get(15,TimeUnit.SECONDS)
            requests.forEach { check(it.get(15,TimeUnit.SECONDS)==first) }
            check(sql.queryForList("SELECT job_id FROM generation_jobs WHERE account_id=?",account).size==1)
            check(notify(true)==first && status().path("notifyWhenReady").asBoolean())
            check(notify(false,409).path("code").asString()=="IDEMPOTENCY_CONFLICT")
            worker.process(worker.claim()!!)
            return
        }
        val tomorrow=start.atStartOfDay(ZoneOffset.UTC).toInstant()
        fun advance(waiting:Boolean) {
            calendar=calendar+mapOf("openDay" to start.toString(),"openedAt" to tomorrow.toString(),
                "closesAt" to tomorrow.plusSeconds(86400).toString(),"awaitingOpening" to waiting)
        }
        if(checkpoint=="WAITING") advance(true)
        if(checkpoint=="TRAVEL") travel=true
        generate()
        worker.process(worker.claim()!!)
        val result=status()
        if (checkpoint=="INTERNAL") {
            check(result.path("status").asString()=="FAILED" && !result.path("retryable").asBoolean()) { result.toString() }
            return
        }
        check(result.path("status").asString()=="COMPLETED") { result.toString() }
        val uri="/meal-plans/"+result.path("resultPlanId").asString()
        when(checkpoint) {
            "GRID","SKIP" -> {
                advance(false)
                if (checkpoint=="GRID") verifyGrid(uri) else verifySkip(uri,tomorrow)
            }
            "PURCHASE_TODAY" -> {
                advance(false)
                val path="/meal-plan-ingredients/preview"
                val dates=mapOf("from" to start,"to" to start)
                val before=call(path,dates)
                check(before.path("cooks").any { it.path("requestedServings").intValue()==7 })
                noGoalFrom=start.plusDays(1)
                check(call(path,dates)==before)
                check(call(path,dates+("to" to start.plusDays(1)),409).path("code").asString()=="NO_CALORIE_GOAL")
                revoked=true
                check(call(path,dates,409).path("code").asString()=="RECIPE_REVOKED")
                revoked=false
                profileExclusions=listOf(ingredient)
                check(call(path,dates,409).path("code").asString()=="RESTRICTIONS_CHANGED")
            }
            "CANCEL_REMOVE","CANCEL_RETRY","LATE_COMPLETION","STALE_COMPLETION" -> {
                advance(false)
                verifySharedCookAfterClose(uri,tomorrow)
            }
            "SHARED_LINKS" -> {
                advance(false)
                verifySharedLinks(uri,tomorrow)
            }
            "PRESENTATION" -> {
                advance(false)
                verifyAppliedCards(uri,tomorrow)
            }
            "RECALC" -> {
                advance(false)
                verifyRemainingDay(uri,tomorrow)
            }
            "FRESH" -> {
                advance(false)
                val id=uri.substringAfterLast('/')
                // Published snapshots must still be readable by a version-one Planner after rollback.
                check(sql.queryForObject("""SELECT count(*) FROM generation_inputs g
                    JOIN plan_days d ON d.account_id=g.account_id AND d.plan_id=?
                    WHERE g.account_id=? AND g.job_id=? AND g.schema_version=1
                    AND g.context #> '{user,goal}' IS NULL AND d.targets->>'outcome'='CALCULATED'
                    AND d.targets=g.context->'user'->'days'->d.day_index->'targets'""",
                    Int::class.java,UUID.fromString(id),account,job)==7)
                val published=plan(id)
                check(published.path("freshness").asString()=="CURRENT")
                val original=published.path("days")
                check(original.path(2).path("cheatDay").asBoolean())
                check(original.all { it.path("items").size()==2 && it.path("kind").asString()=="ORDINARY" })
                for (target in listOf(4,-1,2)) {
                    markedDay=target
                    markerRevision++
                    val updated=plan(id)
                    check(updated.path("freshness").asString()=="CURRENT")
                    check(updated.path("week")==published.path("week") && updated.path("cooks")==published.path("cooks"))
                    updated.path("days").forEachIndexed { i,day ->
                        check(day.path("cheatDay").asBoolean()==(i==target))
                        check(day.path("items")==original.path(i).path("items"))
                    }
                }
                check(call("$uri/regenerate",mapOf("expectedRevision" to 1,"confirmDiscardChanges" to true),409)
                    .path("code").asString()=="REGENERATION_FORBIDDEN")
                calendar=calendar+mapOf("openDay" to start.plusDays(1).toString(),
                    "openedAt" to tomorrow.plusSeconds(86400).toString(),"closesAt" to tomorrow.plusSeconds(172800).toString())
                check(plan(id).path("freshness").asString()=="CURRENT")
                revisedGoal=true
                check(plan(id).path("freshness").asString()=="INPUT_CHANGED")
                // Removing a future item does not make a subsequently skipped date editable.
                revisedGoal=false
                val item=original.path(2).path("items").first().path("planItemId").asString()
                val command=mapOf("expectedRevision" to 1,"changes" to listOf(mapOf("action" to "REMOVE","itemId" to item)))
                val proposal=call("$uri/changes",command)
                val applied=call("$uri/changes",command+("confirmationDigest" to proposal.path("confirmationDigest").asString()))
                val undo="$uri/changes/"+applied.path("changeId").asString()+"/undo"
                calendar=calendar+mapOf("openDay" to start.plusDays(3).toString(),
                    "openedAt" to tomorrow.plusSeconds(259200).toString(),"closesAt" to tomorrow.plusSeconds(345600).toString())
                travel=true
                val failure=call(undo,mapOf("expectedRevision" to 2),409)
                check(failure.path("code").asString()=="UNDO_UNAVAILABLE") { failure.toString() }
                travel=false
                val closed=call(undo,mapOf("expectedRevision" to 2),409)
                check(closed.path("code").asString()=="DAY_CLOSED") { closed.toString() }
            }
            "TRAVEL" -> {
                val skipped=plan(uri.substringAfterLast('/')).path("days").path(2)
                check(skipped.path("kind").asString()=="TRAVEL_SKIPPED" && skipped.path("items").isEmpty)
                val path="$uri/days/${start.plusDays(2)}/meals/LUNCH/alternatives"
                check(call(path,mapOf("expectedRevision" to 1),409).path("code").asString()=="DAY_UNAVAILABLE")
            }
            "TRACE" -> {
                plan(uri.substringAfterLast('/'))
                check(traced.containsAll(listOf("context","pins"))) { traced.toString() }
            }
            "FRACTION" -> {
                val item=plan(uri.substringAfterLast('/')).path("days").first().path("items").first().path("planItemId").asString()
                val reply=call("$uri/changes",mapOf("expectedRevision" to 1,"changes" to listOf(
                    mapOf("action" to "RESIZE","itemId" to item,"servingCount" to "0.5"))))
                check(reply.path("status").asString()=="CORRECTION_REQUIRED")
                check(reply.path("corrections").none { it.path("itemId").asString()==item })
                val correction=reply.path("corrections").first { it.path("servingCount").asString()=="1.5" }
                discouragedResize(uri,item,correction)
            }
        }
    }

    @Volatile private var shuffleDigest:String?=null

    private fun shuffleWithAdjacentChanges(uri:String):Long {
        val path="$uri/changes"
        val current=plan(uri.substringAfterLast('/'))
        val used=current.path("cooks").toList().map { it.path("selection").path("recipeId").asString() }.toSet()
        val spare=cards.subList(1,15).filter { (it["selection"] as Map<*,*>)["recipeId"].toString() !in used }
        val first=current.path("days").first().path("items")
        val second=current.path("days").path(1).path("items")
        var revision=current.path("week").path("revision").longValue()
        fun action(name:String,item:JsonNode)=mapOf("action" to name,"itemId" to item.path("planItemId").asString())
        fun request(ops:List<Map<String,String>>)=mapOf("expectedRevision" to revision,"changes" to ops)
        fun confirm(ops:List<Map<String,String>>,proposal:JsonNode):JsonNode {
            val command=request(ops)
            val result=call(path,command+("confirmationDigest" to proposal.path("confirmationDigest").asString()))
            check(result.path("status").asString()=="APPLIED" && result.path("revision").longValue()==revision+1)
            revision++
            return result.path("affectedDays").first().path("items")
        }
        fun preview(ops:List<Map<String,String>>,index:Int):JsonNode {
            // Give SHUFFLE exactly one new dinner recipe. Only the serving size can vary.
            shuffleDigest=spare[index]["selectionDigest"].toString()
            val proposal=call(path,request(ops))
            check(call(path,request(ops.reversed()))==proposal)
            return proposal
        }
        // Each day targets 100 kcal. Increase the second lunch to 100 before reducing it back to 50.
        val grow=listOf(action("RESIZE",second.first())+("servingCount" to "2"))
        val grown=confirm(grow,call(path,request(grow)))
        val remove=listOf(action("REMOVE",first.first()),action("SHUFFLE",first.last()))
        val resize=listOf(action("SHUFFLE",grown.last()),action("RESIZE",grown.first())+("servingCount" to "1"))
        try {
            val original=request(remove)
            val withoutLunch=preview(remove,0)
            val smallerLunch=preview(resize,1)
            check(listOf(withoutLunch,smallerLunch).all { result ->
                result.path("status").asString()=="PROPOSAL" &&
                    result.path("warnings").none { it.asString()=="OUTSIDE_TARGETS" }
            }) { "REMOVE warnings=${withoutLunch.path("warnings")}, RESIZE status=${smallerLunch.path("status")}" }
            val twoMeals=confirm(resize,smallerLunch)
            check(twoMeals.toList().map { it.path("servingCount").asString() }==listOf("1","1"))
            check(twoMeals.last().path("plannedCookId")!=grown.last().path("plannedCookId"))
            check(call(path,original,409).path("code").asString()=="PLAN_VERSION_CONFLICT")
            val dinner=confirm(remove,preview(remove,0)).single()
            check(dinner.path("mealType").asString()=="DINNER" && dinner.path("servingCount").asString()=="2")
            check(dinner.path("plannedCookId")!=first.last().path("plannedCookId"))
            return revision
        } finally { shuffleDigest=null }
    }

    private fun discouragedResize(uri:String,item:String,correction:JsonNode) {
        val alternatives="$uri/items/$item/alternatives"
        val query=mapOf("expectedRevision" to 1)
        val first=call(alternatives,query)
        val second=call(alternatives,query+("cursor" to first.path("nextCursor").asString()))
        val all=first.path("search").toList()+second.path("search").toList()
        check(all.size==34 && all.distinctBy { it.path("selectionDigest") to it.path("servingCount") }.size==34)
        check(!second.hasNonNull("nextCursor"))
        val selected=call(alternatives,query+("titleContains" to "Test card 31")).path("search")
        check(selected.size()==2 && selected.all { it.path("title").asString()=="Test card 31" })

        val changes="$uri/changes"
        fun apply(revision: Long,ops: List<Any>,warning:String): JsonNode {
            val command=mapOf("expectedRevision" to revision,"changes" to ops)
            val preview=call(changes,command)
            check(preview.path("status").asString()=="PROPOSAL" && preview.path("warnings").any { it.asString()==warning })
            val result=call(changes,command+("confirmationDigest" to preview.path("confirmationDigest").asString()))
            check(result.path("status").asString()=="APPLIED" && result.path("revision").longValue()==revision+1)
            return result
        }
        // Split a pair of lunch portions across days, then replace one and correct the other atomically.
        val split=apply(1,listOf(mapOf("action" to "RESIZE","itemId" to item,"servingCount" to "0.5"),
            correction),"OUTSIDE_TARGETS")
        val days=split.path("affectedDays")
        val lunch=days.first().path("items").first()
        val sibling=days.drop(1).map { it.path("items").first() }.single { it.path("servingCount").asString()!="1" }
        // The extra serving would make the detached allocation fractional (1.5).
        val fractional=call(changes,mapOf("expectedRevision" to 2,"changes" to listOf(
            mapOf("action" to "RESIZE","itemId" to lunch.path("planItemId"),"servingCount" to "1.5"))))
        check(fractional.path("status").asString()=="CORRECTION_REQUIRED")
        check(fractional.path("affectedCooks").single()==lunch.path("plannedCookId"))
        check(fractional.path("affectedItems").any { it==lunch.path("planItemId") })
        check(fractional.path("corrections").any { it.path("itemId")==sibling.path("planItemId") &&
            it.path("servingCount").asString()=="0.5" })
        val pick=mapOf("action" to "REPLACE","itemId" to lunch.path("planItemId").asString(),
            "selection" to selected.first().path("selection"),"servingCount" to "1")
        val applied=apply(2,listOf(pick,mapOf("action" to "RESIZE","itemId" to sibling.path("planItemId").asString(),
            "servingCount" to "1")),"DO_NOT_RECOMMEND")
        check(applied.path("affectedDays").size()==days.size() && days.size()>1)
        check(applied.path("affectedDays").all { it.path("revision")==applied.path("revision") })
        check(applied.path("affectedDays").drop(1).all { it.path("items").first().path("plannedCookId")==lunch.path("plannedCookId") })
        check(applied.path("affectedDays").first().path("items").first().path("plannedCookId")!=lunch.path("plannedCookId"))
        val current=applied.path("affectedDays").first().path("items").first()
        check(current.path("planItemId")!=lunch.path("planItemId"))
        check(applied.path("allocations").first().path("itemId")==current.path("planItemId"))
        check(applied.path("cooks").any { it.path("plannedCookId")==current.path("plannedCookId") })
        // The user drops lunch from future menus. This existing lunch-only, discouraged pick
        // must still resize directly using the IDs from REPLACE without an intervening plan read.
        configureTemplate("BREAKFAST","DINNER")
        val resized=apply(applied.path("revision").longValue(),listOf(mapOf("action" to "RESIZE",
            "itemId" to current.path("planItemId").asString(),"servingCount" to "2")),"DO_NOT_RECOMMEND")
        configureTemplate("LUNCH","DINNER")
        val twice=resized.path("affectedDays").first().path("items").first()
        check(twice.path("servingCount").asString()=="2")
        val late="$changes/"+applied.path("changeId").asString()+"/undo"
        call(late,mapOf("expectedRevision" to 3),409)
        call(late,mapOf("expectedRevision" to 4),409)
        val add=mapOf("action" to "ADD","date" to start,"mealType" to "LUNCH",
            "selection" to selected.first().path("selection"),"servingCount" to "1")
        fun rejected(revision:Long)=call(changes,mapOf("expectedRevision" to revision,"changes" to listOf(add)),409)
        check(rejected(4).path("code").asString()=="SLOT_OCCUPIED")
        val removed=apply(4,listOf(mapOf("action" to "REMOVE","itemId" to twice.path("planItemId").asString())),"OUTSIDE_TARGETS")
        check(removed.path("affectedDays").first().path("items").none { it.path("mealType").asString()=="LUNCH" })
        // Template changes apply to future generations. Existing slot types and positions stay fixed.
        configureTemplate("DINNER","LUNCH")
        // Reopen the calendar without keeping the removed ID or its selection.
        val reopened=plan(uri.substringAfterLast('/'))
        val version=reopened.path("week").path("revision").longValue()
        val date=reopened.path("days").first().path("date").asString()
        val emptySlot="$uri/days/$date/meals/LUNCH/alternatives"
        val querySlot=mapOf("expectedRevision" to version,"titleContains" to "Test card 31")
        call(emptySlot,querySlot+("expectedRevision" to version-1),409)
        call("$uri/days/$date/meals/DINNER/alternatives",querySlot,409)
        call("$uri/days/$date/meals/SNACK/alternatives",querySlot,400)
        val available=call(emptySlot,querySlot)
        check(available.path("personal").isEmpty && available.path("search").size()==2)
        val choice=available.path("search").first { it.path("servingCount").asString()=="1" }
        check(choice.path("affectedItems").isEmpty && choice.path("affectedCooks").isEmpty)
        check(choice.path("nutritionDelta").path("calories").asString().toBigDecimal().signum()>0)
        val refill=mapOf("action" to "ADD","date" to date,"mealType" to "LUNCH",
            "selection" to choice.path("selection"),"servingCount" to choice.path("servingCount").asString())
        val restored=apply(version,listOf(refill),"DO_NOT_RECOMMEND")
        check(call(emptySlot,querySlot+("expectedRevision" to version+1),409).path("code").asString()=="SLOT_OCCUPIED")
        fun lunchOnFirstDay(response:JsonNode):JsonNode {
            val items=response.path("affectedDays").first().path("items")
            check(items.toList().map { it.path("mealType").asString() }==listOf("LUNCH","DINNER"))
            check(items.toList().map { it.path("position").intValue() }==listOf(0,1))
            return items.first()
        }
        val restoredLunch=lunchOnFirstDay(restored)
        configureTemplate("BREAKFAST","DINNER")
        val secondLunch=applied.path("affectedDays").path(1).path("items").first()
        val moved=apply(6,listOf(
            mapOf("action" to "REMOVE","itemId" to restoredLunch.path("planItemId").asString()),
            mapOf("action" to "MOVE","itemId" to secondLunch.path("planItemId").asString(),
                "date" to start,"mealType" to "LUNCH")),"OUTSIDE_TARGETS")
        check(lunchOnFirstDay(moved).path("plannedCookId")==secondLunch.path("plannedCookId"))
        val inserted=apply(7,listOf(add+("date" to start.plusDays(1))),"DO_NOT_RECOMMEND")
        check(inserted.path("affectedDays").first().path("date").asString()==start.plusDays(1).toString())
        lunchOnFirstDay(inserted)
        val finalRevision=shuffleWithAdjacentChanges(uri)
        val opened=start.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()
        calendar=calendar+mapOf("openDay" to start.plusDays(1).toString(),"openedAt" to opened.toString(),
            "closesAt" to opened.plusSeconds(86400).toString())
        check(rejected(finalRevision).path("code").asString()=="DAY_CLOSED")
    }

    private fun checkAppliedCards(receipt:JsonNode,calendarPlan:JsonNode) {
        check(receipt.path("status").asString()=="APPLIED")
        val dates:Set<JsonNode> = receipt.path("affectedDays").toList().map { it.path("date") }.toSet()
        check(dates.isNotEmpty())
        val days=calendarPlan.path("days").deepCopy()
        for (day in days) for (item in day.path("items")) {
            (item as tools.jackson.databind.node.ObjectNode).put("completionVerified",false)
        }
        check(receipt.path("affectedDays").toList()==days.toList().filter { it.path("date") in dates })
        val attached=receipt.path("affectedDays").toList().flatMap { it.path("items").toList() }
            .map { it.path("plannedCookId") }.toSet()
        val (visible,released)=receipt.path("cooks").toList().partition { it.path("plannedCookId") in attached }
        check(visible.map { it.path("plannedCookId") }.toSet()==attached)
        check(visible==calendarPlan.path("cooks").toList().filter { it.path("plannedCookId") in attached })
        // A started batch that lost its last assignment is retained in the receipt but omitted from calendar days.
        check(released.all { it.path("status").asString() in setOf("IN_PROGRESS","COMPLETED") })
    }

    private fun verifyAppliedCards(uri:String,opening:Instant) {
        fun current()=plan(uri.substringAfterLast('/'))
        val day=current().path("days").first()
        val cook=day.path("items").first().path("plannedCookId").asString()
        val session=startCook(cook)
        sessionFact(cook,mapOf("accountId" to account,"sessionId" to session,"version" to 2,
            "status" to "COMPLETED","actualYield" to "1","completedAt" to opening.plusSeconds(60)))

        // Remove dinner. Lunch is still blocked by its shortfall, with a smaller portion suggested.
        revisedGoal=true // Force an explicit confirmation for the changed day total.
        extraFreeDay=true
        val path="$uri/changes"
        val body=mapOf("expectedRevision" to current().path("week").path("revision").longValue(),"changes" to listOf(
            mapOf("action" to "REMOVE","itemId" to day.path("items").last().path("planItemId").asString()),
            mapOf("action" to "REMOVE","itemId" to current().path("days").path(3).path("items").last().path("planItemId").asString())))
        val proposal=call(path,body)
        check(proposal.path("status").asString()=="PROPOSAL")
        val input=body+("confirmationDigest" to proposal.path("confirmationDigest").asString())
        val key=UUID.randomUUID()
        val result=call(path,input,key=key)
        checkAppliedCards(result,current())
        val days=result.path("affectedDays")
        check(days.size()==2 && days.last().path("cheatDay").asBoolean())
        val lunch=days.first().path("items").single()
        check(lunch.path("availability").asString()=="BLOCKED" && lunch.path("suggestedServingCount").asString()=="1")
        check(days.last().path("items").all { it.path("availability").asString()=="AVAILABLE" })
        check(result.path("cooks").any { it.path("storageWarning").asBoolean() })

        // Toggling a marker must preserve the applied edit, even when a surviving dish is revoked.
        revisedGoal=false
        extraFreeDay=false
        revoked=true
        val updated=current()
        check(!updated.path("days").path(3).path("cheatDay").asBoolean())
        check(updated.path("days").path(3).path("items").single().path("availability").asString()=="BLOCKED")
        check(updated.path("week").path("revision")==result.path("revision"))
        contextOffline=true
        check(call(path,input,key=key)==result)
    }

    private fun verifyGrid(uri:String) {
        fun current()=calendar().path("plans").single()
        fun lunch()=current().path("days").first().path("items").first()
        val first=lunch()
        val item=first.path("planItemId").asString()
        check(first.path("amount").asString()=="4" && first.path("nutrition").path("calories").asString()=="200")
        check(first.path("portionPolicy")==mapper.valueToTree<JsonNode>(pieces))
        val pinned=read("plan-items/$item",caller="nutrition")
        val client=MealPlannerClient(URI.create(base.removeSuffix("/v1")),true)
        val snapshot=client.getDiaryAssignment(UUID.fromString(item),account,workload("nutrition"),token,trace)
        check(snapshot.amount=="4" && snapshot.portionPolicy?.defaultAmount=="3" && snapshot.sessionId==null)
        val planned=client.getPlannedCookAssignment(snapshot.plannedCookId,account,workload("recipe"),token,trace)
        check(planned.planId==snapshot.planId && planned.revision==snapshot.revision && planned.selection==snapshot.selection)
        check(!pinned.hasNonNull("sessionId") && pinned.path("amount").asString()=="4")
        check(pinned.path("portionPolicy")==first.path("portionPolicy") && pinned.path("nutrition")==first.path("nutrition"))
        check(pinned.path("nutritionTotal").path("calories").asString()=="200" && pinned.path("basisYield").path("value").asString()=="4")
        val version=mapOf("expectedRevision" to 1)
        val options=call("$uri/items/$item/alternatives",version).path("search").toList()
        val sizes=options.map { it.path("servingCount").asString() }.toSet()
        check(sizes==setOf("2","3","4","5","6")) { "Offered sizes $sizes for $first" }
        check(options.all { it.path("portionPolicy")==first.path("portionPolicy") })
        fun resize(count:String)=version+("changes" to listOf(mapOf("action" to "RESIZE","itemId" to item,"servingCount" to count)))
        for (invalid in listOf("1","2.5","2.73","7")) {
            val result=call("$uri/changes",resize(invalid),if(invalid=="2.73") 400 else 409)
            check(result.hasNonNull("code"))
        }
        alteredPolicy=true
        check(call("$uri/changes",resize("6"),409).path("code").asString()=="RECIPE_UNAVAILABLE")
        alteredPolicy=false
        val preview=call("$uri/changes",resize("6"))
        val applied=call("$uri/changes",resize("6")+("confirmationDigest" to preview.path("confirmationDigest")))
        checkAppliedCards(applied,current())
        check(lunch().path("amount").asString()=="6")
        val purchase=call("/meal-plan-ingredients/preview",mapOf("from" to start,"to" to start))
        check(purchase.path("ingredients").single().path("displayAmount").asString()=="700")
        val path="$uri/days/$start/recalculation"
        val body=mapOf("expectedRevision" to 2)
        val proposal=call(path,body)
        check(proposal.path("allocations").single().path("servingCount").asString()=="4")
        val result=call("$path/confirm",body+mapOf("previewId" to proposal.path("previewId"),"digest" to proposal.path("digest")))
        checkAppliedCards(result,current())
        check(lunch().path("nutrition")==first.path("nutrition"))
        val previous=lunch().path("planItemId").asString()
        val replacement=options.first { it.path("servingCount").asString()=="4" }
        val replace=mapOf("expectedRevision" to 3,"changes" to listOf(mapOf("action" to "REPLACE",
            "itemId" to previous,"selection" to replacement.path("selection"),"servingCount" to "4")))
        val response=call("$uri/changes",replace)
        val changed=if(response.hasNonNull("confirmationDigest")) call("$uri/changes",
            replace+("confirmationDigest" to response.path("confirmationDigest"))) else response
        checkAppliedCards(changed,current())
        check(lunch().path("planItemId").asString()!=previous && lunch().path("amount").asString()=="4")
        check(lunch().path("portionPolicy")==first.path("portionPolicy") && lunch().path("nutrition")==first.path("nutrition"))
    }

    private fun verifySkip(uri:String,opening:Instant) {
        fun current()=calendar().path("plans").single()
        fun meals()=current().path("days").first().path("items")
        val before=current()
        val first=meals().first()
        val item=first.path("planItemId").asString()
        val path="$uri/items/$item/skip"
        val body=mapOf("expectedRevision" to 1)
        val key=UUID.randomUUID()
        pendingLinks=mapOf(UUID.fromString(item) to 1)
        check(meals().first().path("completion").asString()=="EATEN")
        check(call(path,body,409).path("code").asString()=="ALREADY_EATEN")
        pendingLinks=emptyMap()
        val beforeSkip=link(first)+mapOf("active" to false,"dayVersion" to 1,"factVersion" to 2)
        val skipped=call(path,body,key=key)
        check(sql.queryForObject("SELECT count(*) FROM diary_fact_links WHERE account_id=?",Int::class.java,account)==0)
        check(diaryFact(beforeSkip,at=Instant.now().minusSeconds(10)))
        check(skipped.path("completion").asString()=="SKIPPED" && skipped.path("revision").longValue()==2L)
        check(call(path,body,key=key)==skipped)
        check(call(path,body,409).path("code").asString()=="PLAN_VERSION_CONFLICT")
        check(meals().first().path("completion").asString()=="SKIPPED")
        check(meals().last().path("completion").asString()=="PLANNED")
        diaryOffline=true
        check(meals().first().path("completion").asString()=="UNKNOWN")
        check(!calendar().path("recalculationAvailable").asBoolean())
        check(call("$uri/days/$start/recalculation",mapOf("expectedRevision" to 2),503).path("code").asString()=="NUTRITION_UNAVAILABLE")
        diaryOffline=false
        check(before.path("cooks")==current().path("cooks"))
        // Unlinked or historical diary calories are already in the day's total.
        consumed=Nutrition.ZERO.copy(calories=50.toBigDecimal())
        val remaining="$uri/days/$start/recalculation"
        check(call(remaining,mapOf("expectedRevision" to 2),409).path("code").asString()=="NO_CHANGES_NEEDED")
        consumed=Nutrition.ZERO
        val recalc=call(remaining,mapOf("expectedRevision" to 2))
        check(recalc.path("allocations").none { it.path("itemId").asString()==item })
        consumed=Nutrition.ZERO.copy(calories=10.toBigDecimal())
        check(call("$remaining/confirm",mapOf("expectedRevision" to 2,"previewId" to recalc.path("previewId"),
            "digest" to recalc.path("digest")),409).hasNonNull("code"))
        consumed=Nutrition.ZERO
        val assignment=read("plan-items/$item",caller="nutrition")
        check(meals().first().path("completion").asString()=="SKIPPED")
        val fact=link(assignment)
        check(diaryFact(fact))
        check(meals().first().path("completion").asString()=="EATEN")
        check(call(path,mapOf("expectedRevision" to 2),409).path("code").asString()=="ALREADY_EATEN")
        check(diaryFact(fact+mapOf("active" to false,"dayVersion" to 2,"factVersion" to 2)))
        check(meals().first().path("completion").asString()=="PLANNED")
        check(call(path,body,key=key)==skipped)
        val again=link(assignment)
        check(diaryFact(again))
        pendingRemoval=UUID.fromString(item)
        val removedAt=Instant.now().minusSeconds(1)
        val next=call(path,mapOf("expectedRevision" to 2))
        check(meals().first().path("completion").asString()=="SKIPPED")
        check(diaryFact(again+mapOf("active" to false,"dayVersion" to 4,"factVersion" to 2),at=removedAt))
        pendingRemoval=null
        check(meals().first().path("completion").asString()=="SKIPPED")
        calendar=calendar+mapOf("openDay" to start.plusDays(1).toString(),
            "openedAt" to opening.plusSeconds(86400).toString(),"closesAt" to opening.plusSeconds(172800).toString())
        check(call(path,mapOf("expectedRevision" to next.path("revision")),409).path("code").asString()=="DAY_CLOSED")
    }

    private fun verifyRemainingDay(uri:String,opening:Instant) {
        val cook=plan(uri.substringAfterLast('/')).path("days").first().path("items").first().path("plannedCookId").asString()
        val session=startCook(cook)
        // The measured yield doubled. A single assignment still cannot use two planned portions.
        sessionFact(cook,mapOf("accountId" to account,"sessionId" to session,"version" to 2,
            "status" to "COMPLETED","actualYield" to "2","completedAt" to opening.plusSeconds(60)))
        val revision=plan(uri.substringAfterLast('/')).path("week").path("revision").longValue()
        val path="$uri/days/$start/recalculation"
        val payload=mapOf("expectedRevision" to revision)
        val preview=call(path,payload)
        val input=payload+mapOf("previewId" to preview.path("previewId").asString(),"digest" to preview.path("digest").asString())
        val key=UUID.randomUUID()
        val reply=call("$path/confirm",input,200,key)
        check(reply.path("status").asString()=="APPLIED")
        checkAppliedCards(reply,plan(uri.substringAfterLast('/')))
        check(call("$path/confirm",input,200,key)==reply)
        check(plan(uri.substringAfterLast('/')).path("week").path("revision").longValue()==revision+1)
    }

    private fun verifyRevocation(worker: GenerationWorker) {
        val key=UUID.randomUUID()
        generate()
        call("$jobPath/notification",mapOf("enabled" to false),key=key,method="PUT")
        val running=worker.claim()!!
        revoking=true
        worker.process(running)
        check(!revoking)
        check(sql.queryForList("SELECT cycle_id FROM planning_cycles WHERE account_id=? AND status<>'CLOSED'",account).isEmpty()) {
            "Worker ignored confirmed revocation during $checkpoint"
        }
        check(sql.queryForList("SELECT plan_id FROM plans WHERE account_id=?",account).isEmpty())
        check(sql.queryForObject("SELECT state FROM generation_jobs WHERE job_id=?",String::class.java,job)=="FAILED")
        deliver(initialPeriod.copy(subscriptionPeriodId=UUID.randomUUID(),revision=3,validFrom=now.plusMillis(2)))
        call("$jobPath/notification",mapOf("enabled" to false),409,key,"PUT")
    }

    private fun verifyNewerPeriod(jobs:GenerationJobs,db:MealPlannerDatabase) {
        val period=initialPeriod
        val window=db.forAccount(account,true) {
            requireNotNull(jobs.window(period,today,ZoneOffset.UTC,null,null)).also { jobs.period(period,it,true) }
        }
        val renewed=period.copy(subscriptionPeriodId=UUID.randomUUID(),revision=2,validUntil=now.plusSeconds(432000))
        deliver(renewed)
        val stale=runCatching { db.forAccount(account,true) {
            jobs.enqueue(period,window)
            error("Stale grant restored previous period")
        } }.exceptionOrNull()
        check((stale as? MealPlannerFailure)?.code=="INPUT_CHANGED") { "Stale grant restored previous period" }
        deliver(renewed.copy(status=ProStatus.REVOKED,revision=3))
        check(jobs.active(account)==null)
    }

    private fun verify(worker: GenerationWorker) {
        val key=UUID.randomUUID()
        val endpoint="/meal-plan-generations"
        val reads=changeReads.get()
        val accepted=generate()
        check(accepted.path("jobId").asString()==job.toString())
        check(!status().path("notifyWhenReady").asBoolean())
        val pending=calendar()
        check(pending.path("jobs").single().path("jobId").asString()==job.toString())
        check(pending.path("missingDays").size()==7 && pending.path("missingDays").all {
            it.path("jobId").asString()==job.toString() && it.path("status").asString()=="PENDING"
        })
        calendar(start,start.minusDays(1),400)
        calendar(start,start.plusDays(31),400)
        check(calendar(start,start.plusDays(30)).path("missingDays").size()==31)
        check(changeReads.get()==reads) { "Scheduling and API reads fetched the subscription feed" }
        val first=worker.claim()!!
        check(worker.claim()==null)
        sql.update("UPDATE generation_jobs SET lease_until=now()-interval '1 second' WHERE job_id=?",job)
        val second=worker.claim()!!
        check(second.fence>first.fence && !worker.heartbeat(first))
        worker.process(first)
        // The last remote response arrives after ownership expired, just before the local transaction.
        expireBeforeCommit.set(true)
        worker.process(second)
        check(!expireBeforeCommit.get())
        check(sql.queryForList("SELECT plan_id FROM plans WHERE account_id=?",account).isEmpty())
        check(sql.queryForList("SELECT job_id FROM generation_inputs WHERE account_id=?",account).isEmpty())
        val third = worker.claim()!!
        check(third.fence > second.fence && !worker.heartbeat(second))
        // A second scheduler sees the same job. It finishes before the grant arrives.
        val extension=initialPeriod.copy(revision=2,validUntil=now.plusSeconds(432000))
        deliver(extension) // continuous renewal between enqueue and publication
        holdRequest.set(true)
        val concurrent = java.util.concurrent.CompletableFuture.supplyAsync { generate() }
        try {
            check(grantRequested.await(5,java.util.concurrent.TimeUnit.SECONDS))
            worker.process(third)
        } finally {
            resumeRequest.countDown()
        }
        val joined = concurrent.get(8,java.util.concurrent.TimeUnit.SECONDS)
        check(joined.path("jobId").asString()==job.toString() && schedule()==null)
        val status=call("$endpoint/$job")
        check(status.path("status").asString()=="COMPLETED") { status.toString() }
        var planId=status.path("resultPlanId").asString()
        val plan=plan(planId)
        check(plan.path("days").size()==7 && plan.path("days").all { it.path("items").size()==2 })
        check(plan.path("days").last().path("cheatDay").asBoolean())
        check(plan.path("week").path("coverageWarning").asBoolean())
        check(plan.path("cooks").all { it.path("storageWarning").asBoolean() })
        val day=calendar(start,start)
        check(day.path("jobs").isEmpty && day.path("missingDays").isEmpty)
        val menu=day.path("plans").single()
        check(menu.path("days").single().path("planId").asString()==planId)
        check(menu.path("cooks").all { it.path("activeSeconds").intValue()==60 && it.path("totalSeconds").intValue()==60 &&
            it.path("photoUrl").asString()=="https://images.example.test/photo.jpg" })
        fun firstIntent()=sql.queryForObject("""SELECT count(*) FROM notification_intents
            WHERE account_id=? AND kind='FIRST_PLAN_READY' AND active""",Long::class.java,account)
        check(firstIntent()==0L)
        val choice=menu.path("week").path("firstWeekNotification")
        check(choice.path("jobId").asString()==job.toString() && !choice.path("enabled").asBoolean())
        val receipt=call("$endpoint/$job/notification",mapOf("enabled" to true),key=key,method="PUT")
        check(status().path("notifyWhenReady").asBoolean())
        check(firstIntent()==1L)
        check(plan(planId).path("week").path("firstWeekNotification")==receipt)
        call("$endpoint/$job/notification",mapOf("enabled" to false),method="PUT")
        check(firstIntent()==0L && !status().path("notifyWhenReady").asBoolean())
        check(plan(planId).path("week").path("firstWeekNotification")==choice)
        check(call("$endpoint/$job/notification",mapOf("enabled" to true),key=key,method="PUT")==receipt)
        check(firstIntent()==0L)
        call("$endpoint/$job/notification",mapOf("enabled" to true),method="PUT")
        check(firstIntent()==1L)
        check(sql.queryForObject("SELECT count(*) FROM outbox_events WHERE account_id=?",Long::class.java,account)!!>=1)
        check(issued.isNotEmpty())
        val credentials = issued.toList() + listOf(token,secret,"synthetic-token")
        for (table in listOf("generation_jobs","generation_inputs","planner_commands","outbox_events")) {
            val rows = sql.queryForList("SELECT to_jsonb(t)::text FROM $table t WHERE account_id=?",String::class.java,account)
            check(rows.isNotEmpty() && rows.all { row -> credentials.none { row.orEmpty().contains(it) } }) {
                "Check persisted data in $table"
            }
        }
        purchases(planId)
        val excluded=UUID.randomUUID()
        call(preferencesPath,mapOf("expectedRevision" to 2,
            "avoidedIngredientIds" to listOf(excluded)),method="PATCH")
        check(plan(planId).path("week").path("revision").longValue()==1L)
        val regenerate="/meal-plans/$planId/regenerate"
        val original=plan(planId).path("days").first().path("items").first()
        val originalItem=original.path("planItemId").asString()
        val originalCook=original.path("plannedCookId").asString()
        val historical=link(read("plan-items/$originalItem",caller="nutrition"))
        val started=startCook(originalCook)
        check(diaryFact(historical))
        val payload=mapOf("expectedRevision" to 2,"confirmDiscardChanges" to true)
        val regenerateKey=UUID.randomUUID()
        call(regenerate,payload+("confirmDiscardChanges" to false),400)
        val acceptedAgain=call(regenerate,payload,202,regenerateKey)
        val newJob=UUID.fromString(acceptedAgain.path("jobId").asString())
        check(newJob!=job)
        check(calendar().path("jobs").single().path("jobId").asString()==newJob.toString())
        val replacement=worker.claim()!!
        check(replacement.id==newJob)
        worker.process(replacement)
        planId=call("$endpoint/$newJob").path("resultPlanId").asString()
        read("plan-items/$originalItem",409,"nutrition")
        check(sessionFact(originalCook,mapOf("sessionId" to started,"version" to 2,"status" to "CANCELLED")))
        check(diaryFact(historical+mapOf("factVersion" to 2,"dayVersion" to 2,"active" to false)))
        check(plan(planId).path("week").path("revision").longValue()==1L)
        call("$endpoint/$newJob/notification",mapOf("enabled" to true),method="PUT")
        check(firstIntent()==1L)
        check(call(regenerate,payload,202,regenerateKey)==acceptedAgain)
        val snapshot=plan(planId).path("preferences")
        check(snapshot.path("avoidedIngredientIds").single().asString()==excluded.toString())
        val secrets=sql.queryForObject("""SELECT EXISTS(SELECT FROM generation_inputs WHERE account_id=?
            AND (context::text LIKE ? OR candidates::text LIKE ?))""",Boolean::class.java,account,"%$token%","%$token%")
        check(secrets==false)
        check(plan(planId).path("week").path("status").asString()=="PUBLISHED")
        call("/meal-plans/$planId/approve",mapOf("expectedRevision" to 1),404)
        check(sql.queryForObject("SELECT count(*) FROM notification_intents WHERE account_id=? AND kind LIKE '%APPROVAL%'",
            Long::class.java,account)==0L)
        edits(planId)
        assignments(planId)
        val edited=plan(planId)
        val renewed=extension.copy(subscriptionPeriodId=UUID.randomUUID(),revision=4,validUntil=now.plusSeconds(864000))
        deliver(renewed)
        // A delayed withdrawal for the previous period must not discard the edited menu.
        deliver(extension.copy(revision=3,status=ProStatus.REVOKED))
        val afterRenewal=plan(planId)
        check(afterRenewal.path("week").path("renewalConfirmed").asBoolean())
        check(afterRenewal.path("week").path("revision")==edited.path("week").path("revision"))
        check(afterRenewal.path("days")==edited.path("days") && afterRenewal.path("cooks")==edited.path("cooks"))
        check(call("$jobPath/notification",mapOf("enabled" to true),key=key,method="PUT")==receipt)
        deliver(renewed.copy(revision=5,status=ProStatus.REVOKED))
        plan(planId,code=403)
        if(firstIntent()!=0L) regressions.add("explicit revocation preserved active intents")
        check(regressions.isEmpty()) { regressions.toString() }
        deliver(renewed.copy(subscriptionPeriodId=UUID.randomUUID(),revision=6,validFrom=now.plusMillis(2)))
        check(calendar().path("plans").isEmpty)
        call("$jobPath/notification",mapOf("enabled" to true),409,key,"PUT")
        check(firstIntent()==0L)
    }

    @Volatile private var revoked=false
    @Volatile private var hideCurrent=false
    @Volatile private var markedDay=if (checkpoint=="FRESH") 2 else 6
    @Volatile private var markerRevision=1
    @Volatile private var extraFreeDay=false
    private fun purchases(plan:String) {
        val path="/meal-plan-ingredients/preview"
        val first=UUID.fromString(plan)
        val cycle=requireNotNull(sql.queryForObject("SELECT cycle_id FROM plans WHERE account_id=? AND plan_id=?",
            UUID::class.java,account,first))
        val next=UUID.randomUUID()
        val second=start.plusDays(7)
        fun input(from:LocalDate,to:LocalDate,both:Boolean=false,revision:Int=1)=mapOf(
            "from" to from,"to" to to,"planVersions" to listOfNotNull(
                mapOf("planId" to first,"revision" to 1),
                if(both) mapOf("planId" to next,"revision" to revision) else null))
        val one=input(start,start)
        check(call(path,one).path("ingredients").single().path("displayAmount").asString()=="200")
        check(call(path,input(start.plusDays(6),start.plusDays(6))).path("ingredients").single()
            .path("displayAmount").asString()=="200")
        check(call(path,input(start,second),409).path("details").path("unknownDates").asString()==second.toString())
        revoked=true
        check(call(path,one,409).path("code").asString()=="RECIPE_REVOKED")
        check(plan(plan).path("days").first().path("items").first().path("availability").asString()=="BLOCKED")
        revoked=false
        check(plan(plan).path("freshness").asString()=="CURRENT")

        // Two separate published weeks, same recipe IDs, independent batches.
        val manager=org.springframework.jdbc.datasource.DataSourceTransactionManager(requireNotNull(sql.dataSource))
        org.springframework.transaction.support.TransactionTemplate(manager).executeWithoutResult {
            sql.update("""INSERT INTO plans VALUES(?,?,?,1,?,?,'PUBLISHED',1,now(),'v1','r1')""",account,next,cycle,second,second.plusDays(6))
            sql.update("INSERT INTO plan_revisions VALUES(?,?,1,'GENERATE','fixture')",account,next)
            sql.update("""INSERT INTO generation_jobs(account_id,job_id,cycle_id,week_index,week_start,kind,state,
                grant_id,grant_revision,algorithm_version,seed,result_plan_id,result_revision,completed_at)
                VALUES(?,gen_random_uuid(),?,1,?,'NEXT_WEEK','COMPLETED',gen_random_uuid(),1,'fixture',1,?,1,now())""",
                account,cycle,second,next)
            sql.update("""INSERT INTO plan_days SELECT account_id,?,gen_random_uuid(),start_date+7,local_date+7,day_index,kind,targets
                FROM plan_days WHERE account_id=? AND plan_id=?""",next,account,first)
            sql.update("""INSERT INTO active_plan_dates SELECT account_id,local_date,plan_id,day_id FROM plan_days
                WHERE account_id=? AND plan_id=?""",account,next)
            sql.update("""INSERT INTO planned_cooks
                SELECT account_id,?,gen_random_uuid(),gen_random_uuid(),recipe_id,recipe_version,selection,
                    selection_digest,review_digest,snapshot,base_servings,requested_servings,serving_size,planned_unit,
                    expected_yield,status,version FROM planned_cooks WHERE account_id=? AND plan_id=?""",next,account,first)
            sql.update("""INSERT INTO plan_items SELECT i.account_id,n.plan_id,gen_random_uuid(),d.day_id,n.planned_cook_id,
                    i.meal_type,i.position,i.serving_size,i.planned_unit,i.serving_count,i.planned_amount,i.nutrition,true,1
                FROM plan_items i JOIN planned_cooks c USING(account_id,plan_id,planned_cook_id)
                JOIN plan_days prior USING(account_id,plan_id,day_id)
                JOIN planned_cooks n ON n.account_id=c.account_id AND n.plan_id=? AND n.recipe_id=c.recipe_id
                JOIN plan_days d ON d.plan_id=n.plan_id AND d.day_index=prior.day_index
                WHERE i.account_id=? AND i.plan_id=?""",next,account,first)
        }
        val span=input(start,second.plusDays(1),true)
        val engine=io.ktor.client.engine.cio.CIO.create()
        try {
            val mobile=com.cookie.mobile.generated.api.MealPlanApi(baseUrl=base,httpClientEngine=engine)
            val purchasing=com.cookie.mobile.generated.api.PurchasesApi(baseUrl=base,httpClientEngine=engine)
            mobile.setBearerToken(token)
            purchasing.setBearerToken(token)
            kotlinx.coroutines.runBlocking {
                val from=kotlinx.datetime.LocalDate.parse(start.toString())
                val to=kotlinx.datetime.LocalDate.parse(second.plusDays(1).toString())
                val calendar=mobile.listMealPlans(from,to).body()
                check(calendar.plans.map { it.days.size }==listOf(7,2) && calendar.missingDays.isEmpty())
                check(calendar.plans.all { week ->
                    week.days.all { it.planId==week.week.planId && it.revision==week.week.revision } &&
                        week.cooks.all { it.actualYield==null }
                })
                val week=calendar.plans.first()
                check(week.week.planId==plan && week.days.first().items.first().servingCount.toBigDecimal().signum()>0)
                val input=com.cookie.mobile.generated.model.PurchasePreviewInput(from,to)
                val reply=purchasing.getMealPlanIngredients(input).body()
                check(reply.planVersions.map { it.planId }==listOf(plan,next.toString()))
                check(reply.cooks.size==18 && reply.ingredients.single().exactAmount.numerator=="1800")
            }
        } finally { engine.close() }
        val preview=call(path,span-"planVersions")
        check(preview==call(path,span))
        changedSecondWeek=true
        try {
            check(call(path,span,409).path("code").asString()=="INPUT_CHANGED")
        } finally { changedSecondWeek=false }
        check(preview.path("coverageWarning").asBoolean())
        check(preview.path("ingredients").single().path("displayAmount").asString()=="1800")
        check(preview.path("cooks").size()==18)
        val cook=preview.path("cooks").first().path("plannedCookId").asString()
        val skip=mapOf("plannedCookId" to cook,"groupId" to group)
        check(call(path,span+("excludedGroups" to listOf(skip))).path("ingredients").single().path("displayAmount").asString()=="1700")
        check(call(path,span+("excludedCookIds" to listOf(cook))).path("cooks").size()==17)
        call(path,input(start,second,true,2),409)
        check(plan(plan).path("week").path("status").asString()=="PUBLISHED")
        val uri="/meal-plans/$next"
        fun revision()=plan(uri.substringAfterLast('/')).path("week").path("revision").longValue()
        val days=plan(uri.substringAfterLast('/')).path("days")
        val factItem=days.first().path("items").first().path("planItemId").asString()
        val assignment=read("plan-items/$factItem",caller="nutrition")
        check(revision()==1L)
        check(diaryFact(link(assignment)+("eatenDate" to second)))
        check(plan(uri.substringAfterLast('/')).path("week").path("status").asString()=="PUBLISHED")
        val removed=days.path(3).path("items").first().path("planItemId").asString()
        val remove=mapOf("expectedRevision" to revision(),"changes" to listOf(mapOf("action" to "REMOVE","itemId" to removed)))
        val previewRemoval=call("$uri/changes",remove)
        check(previewRemoval.path("status").asString()=="PROPOSAL")
        call("$uri/changes",remove+("confirmationDigest" to previewRemoval.path("confirmationDigest").asString()))
        val moving=days.path(2).path("items").first()
        val move=mapOf("changes" to listOf(mapOf("action" to "MOVE","itemId" to moving.path("planItemId").asString(),
            "date" to second.plusDays(3),"mealType" to moving.path("mealType").asString())),"expectedRevision" to revision())
        hideCurrent=true
        try {
            revoked=true
            call("$uri/changes",move,409)
            revoked=false
            val proposal=call("$uri/changes",move)
            val changed=call("$uri/changes",move+("confirmationDigest" to proposal.path("confirmationDigest").asString()))
            check(changed.path("status").asString()=="APPLIED")
            check(plan(uri.substringAfterLast('/')).path("days").path(3).path("items").first().path("plannedCookId")==moving.path("plannedCookId"))
        } finally { hideCurrent=false; revoked=false }
        // Moving the first item left a single independent cook on day three.
        verifyRetryCook(uri,second.plusDays(2))
        verifyMarkerMove(second)
    }

    private fun startCook(cook:String):UUID {
        read("planned-cooks/$cook")
        val id=UUID.randomUUID()
        check(sessionFact(cook,mapOf("sessionId" to id,"status" to "IN_PROGRESS","version" to 1)))
        return id
    }

    private fun verifySharedLinks(uri:String,opening:Instant) {
        fun current()=calendar().path("plans").single()
        fun lunch(index:Int)=current().path("days").path(index).path("items").first()
        val neighbor=lunch(0)
        val cook=neighbor.path("plannedCookId").asString()
        val original=neighbor.path("planItemId").asString()
        val known=link(read("plan-items/$original",caller="nutrition"))
        val delayed=link(read("plan-items/"+lunch(2).path("planItemId").asString(),caller="nutrition"))
        check(diaryFact(known))
        calendar=calendar+mapOf("openDay" to start.plusDays(1).toString(),
            "openedAt" to opening.plusSeconds(86400).toString(),"closesAt" to opening.plusSeconds(172800).toString())
        val removed=lunch(1).path("planItemId").asString()
        val path="$uri/changes"
        val body=mapOf("expectedRevision" to current().path("week").path("revision"),
            "changes" to listOf(mapOf("action" to "REMOVE","itemId" to removed)))
        val preview=call(path,body)
        val result=call(path,body+("confirmationDigest" to preview.path("confirmationDigest")))
        check(preview.path("affectedItems").single().asString()==removed)
        check(result.path("affectedItems").size()==6 && result.path("affectedItems").none { it.asString()==removed })
        check(lunch(0).path("planItemId").asString()==original && lunch(0).path("completion").asString()=="EATEN")
        check(diaryFact(delayed) && lunch(2).path("completion").asString()=="EATEN")
        check(diaryFact(known+mapOf("factVersion" to 2,"dayVersion" to 2,"active" to false)))
        check(lunch(0).path("completion").asString()=="PLANNED")
        val batch=current().path("cooks").single { it.path("plannedCookId").asString()==cook }
        check(batch.path("requestedServings").asInt()==7 && batch.path("releasedAmount").asString()=="1")
        check(read("planned-cooks/$cook").path("requestedServings").asInt()==7)
        restore(uri,result)
        check(lunch(1).path("planItemId").asString()!=removed && lunch(1).path("plannedCookId").asString()==cook)
        check(lunch(2).path("completion").asString()=="EATEN")
        check(current().path("cooks").single { it.path("plannedCookId").asString()==cook }
            .path("releasedAmount").asString().toBigDecimal().signum()==0)
        val grow=mapOf("expectedRevision" to current().path("week").path("revision"),
            "changes" to listOf(mapOf("action" to "RESIZE","itemId" to lunch(1).path("planItemId"),"servingCount" to "2")))
        val separate=call(path,grow)
        check(separate.path("warnings").any { it.asString()=="SHARED_COOK" })
        call(path,grow+("confirmationDigest" to separate.path("confirmationDigest")))
        check(lunch(1).path("plannedCookId").asString()!=cook)
        check(lunch(0).path("planItemId").asString()==original && lunch(2).path("completion").asString()=="EATEN")
    }

    private fun verifySharedCookAfterClose(uri:String,opening:Instant) {
        fun current()=calendar().path("plans").single()
        fun lunches(plan:JsonNode)=plan.path("days").toList().mapNotNull { day ->
            day.path("items").firstOrNull { it.path("mealType").asString()=="LUNCH" }
        }
        val original=lunches(current())
        val cook=original.first().path("plannedCookId").asString()
        check(original.size==7 && original.all { it.path("plannedCookId").asString()==cook })
        val session=startCook(cook)
        // A confirmed link in the closing day must survive every change to another day.
        val first=original.first().path("planItemId").asString()
        check(diaryFact(link(read("plan-items/$first",caller="nutrition"))))
        val fact=mapOf("accountId" to account,"sessionId" to session,"version" to 2)
        if (checkpoint=="STALE_COMPLETION") {
            sessionFact(cook,fact+mapOf("status" to "COMPLETED","actualYield" to "7","completedAt" to opening.minusSeconds(1)))
            val stale=mapOf("expectedRevision" to current().path("week").path("revision"),
                "changes" to listOf(mapOf("action" to "REMOVE","itemId" to original[1].path("planItemId"))))
            check(call("$uri/changes",stale,409).path("code").asString()=="STORAGE_WINDOW_EXCEEDED")
            return
        }
        val late=checkpoint=="LATE_COMPLETION"
        if (!late) sessionFact(cook,fact+("status" to "CANCELLED"))
        calendar=calendar+mapOf("openDay" to start.plusDays(1).toString(),
            "openedAt" to opening.plusSeconds(86400).toString(),"closesAt" to opening.plusSeconds(172800).toString())
        if (late) {
            val completion=fact+mapOf("status" to "COMPLETED","completedAt" to opening.plusSeconds(90000))
            sessionFact(cook,completion+("actualYield" to "5"))
            // Six servings remain, including the protected serving on the closed day.
            val remove=mapOf("action" to "REMOVE","itemId" to original[1].path("planItemId"))
            val request=mapOf("expectedRevision" to current().path("week").path("revision"),"changes" to listOf(remove))
            check(call("$uri/changes",request,409).path("code").asString()=="YIELD_EXCEEDED")
            sessionFact(cook,completion+mapOf("version" to 3,"actualYield" to "6"))
        }

        val before=current()
        val items=lunches(before)
        check(items.first().path("confirmedLinkCount").intValue()==1)
        val retry=checkpoint=="CANCEL_RETRY"
        fun request(index:Int)=mapOf("expectedRevision" to before.path("week").path("revision").longValue(),
            "changes" to listOf(mapOf("action" to if(retry) "RETRY_COOK" else "REMOVE","itemId" to items[index].path("planItemId"))))
        val path="$uri/changes"
        check(call(path,request(0),409).path("code").asString()=="DAY_CLOSED")
        val body=request(1)
        val preview=call(path,body)
        check(preview.path("status").asString()=="PROPOSAL")
        check(preview.path("affectedItems").none { it==items.first().path("planItemId") })
        val confirmed=body+("confirmationDigest" to preview.path("confirmationDigest").asString())
        if (retry) {
            val resize=mapOf("action" to "RESIZE","itemId" to items[2].path("planItemId"),"servingCount" to "0.5")
            val retryOp=mapOf("action" to "RETRY_COOK","itemId" to items[1].path("planItemId"))
            val fractional=call(path,body+("changes" to listOf(resize,retryOp)))
            check(fractional.path("status").asString()=="CORRECTION_REQUIRED")
            check(fractional.path("corrections").none { it.path("itemId").asString()==first })
        }
        // A read between preview and confirmation neither reserves nor revises the plan.
        val former=items[if(retry) 2 else 1].path("planItemId").asString()
        val observed=read("plan-items/$former",caller="nutrition")
        val key=UUID.randomUUID()
        val applied=call(path,confirmed,key=key)
        check(call(path,confirmed,key=key)==applied)
        read("plan-items/$former",409,"nutrition")
        val after=current()
        check(diaryFact(link(observed)))
        check(current()==after)
        checkAppliedCards(applied,after)
        val remaining=lunches(after)
        check(remaining.first()==items.first())
        val old=after.path("cooks").single { it.path("plannedCookId").asString()==cook }
        check(old.path("sessionId").asString()==session.toString())
        check(old.path("status").asString()==if(late) "COMPLETED" else "CANCELLED")
        if (retry) {
            val next=remaining[1].path("plannedCookId")
            check(next.asString()!=cook && remaining.size==7 && remaining.drop(1).all { it.path("plannedCookId")==next })
            check(remaining.drop(1).none { row -> items.any { it.path("planItemId")==row.path("planItemId") } })
            val batch=after.path("cooks").single { it.path("plannedCookId")==next }
            check(batch.path("status").asString()=="PLANNED" && batch.path("requestedServings").intValue()==6)
            check(sql.queryForObject("""SELECT count(*) FROM planned_cook_lineage
                WHERE account_id=? AND predecessor=? AND successor=?""",Int::class.java,account,
                UUID.fromString(cook),UUID.fromString(next.asString()))==1)
        } else {
            check(remaining.drop(1).map { it.path("planItemId") }==items.drop(2).map { it.path("planItemId") })
            check(remaining.all { it.path("plannedCookId").asString()==cook })
            if (late) {
                check(Instant.parse(old.path("completedAt").asString())==opening.plusSeconds(90000))
                val invalid=fact+mapOf("version" to 4,"status" to "COMPLETED","actualYield" to "6",
                    "completedAt" to opening.minusSeconds(1))
                check(runCatching { sessionFact(cook,invalid) }.exceptionOrNull() is InvalidMealPlannerEvent)
            }
        }
    }

    private fun verifyRetryCook(uri:String,date:LocalDate) {
        fun current()=calendar(date,date).path("plans").single()
        val item=current().path("days").single().path("items").single()
        val cook=item.path("plannedCookId").asString()
        val session=startCook(cook)
        sessionFact(cook,mapOf("accountId" to account,"sessionId" to session,"version" to 2,
            "status" to "CANCELLED"))
        val cancelled=current()
        check(cancelled.path("cooks").single().path("status").asString()=="CANCELLED")
        val body=mapOf("expectedRevision" to cancelled.path("week").path("revision").longValue(),
            "changes" to listOf(mapOf("action" to "RETRY_COOK","itemId" to item.path("planItemId").asString())))
        val reply=call("$uri/changes",body)
        val receipt=if (reply.path("status").asString()=="PROPOSAL") {
            call("$uri/changes",body+("confirmationDigest" to reply.path("confirmationDigest").asString()))
        } else reply
        val after=current()
        val replacement=after.path("cooks").single()
        check(replacement.path("plannedCookId").asString()!=cook && replacement.path("status").asString()=="PLANNED")
        check(sql.queryForObject("SELECT status FROM planned_cooks WHERE account_id=? AND planned_cook_id=?",
            String::class.java,account,UUID.fromString(cook))=="CANCELLED")
        if (receipt.path("cooks")!=after.path("cooks") ||
            receipt.path("affectedCooks").toList()!=listOf(replacement.path("plannedCookId"))) {
            regressions.add("RETRY_COOK returned a detached cancelled cook")
        } else checkAppliedCards(receipt,after)
    }

    private fun verifyMarkerMove(second:LocalDate) {
        val reads=java.util.concurrent.atomic.AtomicInteger()
        val last=second.minusDays(1)
        try {
            // User moves the only marker across the week boundary after the first response.
            markerForWeek={ week ->
                val read=reads.incrementAndGet()
                if (read==2) markerRevision++
                when {
                    week==start && read==1 -> 6
                    week==second && read>=2 -> 0
                    else -> -1
                }
            }
            val marked=calendar(last,second).path("plans").toList().flatMap { it.path("days").toList() }
                .filter { it.path("cheatDay").asBoolean() }.map { it.path("date").asString() }
            if (marked!=listOf(second.toString())) {
                regressions.add("Calendar mixed User override revisions")
                return
            }
            check(reads.get()==4)
            reads.set(0)
            markerForWeek={ reads.incrementAndGet(); markerRevision++; -1 }
            check(calendar(last,second,409).path("code").asString()=="INPUT_CHANGED")
            check(reads.get()==4)
            reads.set(0)
            markerForWeek={
                if (reads.incrementAndGet()==2) {
                    markerRevision++
                    contextOffline=true
                }
                -1
            }
            check(calendar(last,second,503).path("code").asString()=="DEPENDENCY_UNAVAILABLE")
        } finally {
            markerForWeek=null
            contextOffline=false
        }
    }

    private fun edits(planId: String) {
        val path="/meal-plans/$planId"
        fun first()=plan(planId).path("days").first().path("items").first()
        val initial=plan(planId).path("week").path("revision").longValue()
        val old=first()
        val id=old.path("planItemId").asString()
        val uri="$path/items/$id"
        val list=call("$uri/alternatives",mapOf("expectedRevision" to initial))
        check(list.path("personal").size()>0)
        val key=UUID.randomUUID()
        val intent=mapOf("expectedRevision" to initial,"changes" to listOf(mapOf("action" to "SHUFFLE","itemId" to id)))
        val shuffled=call("$path/changes",intent,key=key)
        check(shuffled.path("revision").longValue()==(initial+1))
        check(call("$path/changes",intent,key=key)==shuffled)
        call("$path/changes",intent,409)
        check(first().path("plannedCookId")!=old.path("plannedCookId"))
        val change=shuffled.path("changeId").asString()
        revisedGoal=true
        val undoPath="$path/changes/$change/undo"
        val proposal=call(undoPath,mapOf("expectedRevision" to (initial+1)))
        check(proposal.path("status").asString()=="PROPOSAL" &&
            proposal.path("warnings").any { it.asString()=="OUTSIDE_TARGETS" }) { "Undo skipped revised goal" }
        val undo=call(undoPath,mapOf("expectedRevision" to (initial+1),"confirmationDigest" to proposal.path("confirmationDigest").asString()))
        revisedGoal=false
        check(undo.path("revision").longValue()==(initial+2))
        val restored=first()
        check(restored.path("plannedCookId")!=old.path("plannedCookId"))
        val item=restored.path("planItemId").asString()
        val resize=mapOf("expectedRevision" to (initial+2),"changes" to listOf(
            mapOf("itemId" to item,"action" to "RESIZE","servingCount" to "2")))
        val preview=call("$path/changes",resize)
        check(preview.path("status").asString()=="PROPOSAL" && first()==restored)
        call("$path/changes",resize+("confirmationDigest" to "stale"),409)
        val applied=call("$path/changes",resize+("confirmationDigest" to preview.path("confirmationDigest").asString()))
        check(applied.path("revision").longValue()==(initial+3) && first().path("servingCount").asString()=="2")
        val current=first().path("planItemId").asString()
        val alt=call("$path/items/$current/alternatives",mapOf("expectedRevision" to (initial+3))).path("personal").first()
        val manual=mapOf("expectedRevision" to (initial+3),"changes" to listOf(mapOf(
            "action" to "REPLACE","itemId" to current,"selection" to alt.path("selection"),
            "servingCount" to alt.path("servingCount").asString())))
        val barrier=java.util.concurrent.CyclicBarrier(2)
        val pending=List(2) {
            java.util.concurrent.CompletableFuture.supplyAsync {
                val req=HttpRequest.newBuilder(URI.create("$base$path/changes"))
                    .header("Authorization","Bearer $token").header("Idempotency-Key",UUID.randomUUID().toString())
                    .header("Content-Type","application/json").timeout(Duration.ofSeconds(15))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(manual))).build()
                barrier.await(10,java.util.concurrent.TimeUnit.SECONDS)
                client.send(req,HttpResponse.BodyHandlers.ofString()).statusCode()
            }
        }
        check(pending.map { it.join() }.sorted()==listOf(200,409))
        check(plan(planId).path("week").path("revision").longValue()==(initial+4))
    }

    private fun workload(caller:String)=SignedJWT(
            JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType("workload+jwt")).keyID("workload").build(),
            JWTClaimsSet.Builder().issuer("https://workers.test").audience("meal_planner").subject(caller)
                .issueTime(Date.from(now.minusSeconds(1))).expirationTime(Date.from(now.plusSeconds(180))).build()
        ).apply { sign(ECDSASigner(internalKey)) }.serialize()

    private fun read(path:String,code:Int=200,caller:String="recipe",owner:UUID=account,
                     userToken:String?=token,duplicate:Boolean=false):JsonNode {
        val req=HttpRequest.newBuilder(URI.create(base.removeSuffix("/v1")+"/internal/v1/"+path+"?accountId=$owner"))
            .timeout(Duration.ofSeconds(8)).GET()
        if(caller.isNotEmpty()) req.header("Authorization","Bearer "+workload(caller))
        if(userToken!=null) req.header("X-Cookie-User-Token",userToken)
        if(duplicate) req.header("X-Cookie-User-Token",token)
        val result=client.send(req.build(),HttpResponse.BodyHandlers.ofString())
        check(result.statusCode()==code) { path+" "+result.statusCode()+" "+result.body().take(240) }
        return mapper.readTree(result.body())
    }

    private val regressions=mutableListOf<String>()
    private lateinit var facts:AssignmentFacts

    private fun event(source:AssignmentFacts.Source,payload:Map<String,Any>,key:UUID=UUID.randomUUID(),at:Instant=Instant.now()) =
        facts.handle(source,mapper.writeValueAsBytes(mapOf("event_id" to key,"producer" to source.producer,
            "event_type" to source.type,"event_version" to 1,"occurred_at" to at,
            "aggregate_type" to source.aggregate,"aggregate_id" to payload.getValue(source.id),
            "aggregate_version" to payload.getValue(source.version),"payload" to payload)))

    private fun sessionFact(cook:String,fact:Map<String,Any>) =
        event(AssignmentFacts.Source.RECIPE,mapOf("plannedCookId" to cook,"accountId" to account)+fact)

    private fun link(item:JsonNode)=mapOf("planItemId" to item.path("planItemId").asString(),
        "plannedCookId" to item.path("plannedCookId").asString(),"accountId" to account,
        "mealId" to UUID.randomUUID(),"dishId" to UUID.randomUUID(),"factVersion" to 1,
        "active" to true,"eatenDate" to start.toString(),"dayVersion" to 1)

    private fun diaryFact(fact:Map<String,Any>,key:UUID=UUID.randomUUID(),at:Instant=Instant.now()) =
        event(AssignmentFacts.Source.NUTRITION,fact,key,at)

    private fun restore(uri:String,result:JsonNode) {
        val path="$uri/changes/"+result.path("changeId").asString()+"/undo"
        val body=mapOf("expectedRevision" to result.path("revision"))
        val proposal=call(path,body)
        val restored=if(proposal.path("status").asString()=="APPLIED") proposal
            else call(path,body+("confirmationDigest" to proposal.path("confirmationDigest")))
        check(restored.path("status").asString()=="APPLIED")
    }

    private fun assignments(planId:String) {
        val uri="/meal-plans/$planId"
        fun current()=plan(planId)
        fun first()=current().path("days").first().path("items").first()
        fun version()=current().path("week").path("revision").longValue()
        val initial=version()
        val item=first().path("planItemId").asString()
        val cook=first().path("plannedCookId").asString()
        val assignment=read("plan-items/$item",caller="nutrition")
        check(read("plan-items/$item",caller="nutrition")==assignment)
        read("planned-cooks/$cook")
        check(version()==initial && !assignment.hasNonNull("sessionId"))
        val meal=link(assignment)
        val extra=link(assignment)+("dayVersion" to 2)
        val key=UUID.randomUUID()
        check(runCatching { diaryFact(meal+("accountId" to UUID.randomUUID()),key) }.exceptionOrNull() is InvalidMealPlannerEvent)
        check(runCatching { diaryFact(meal+("plannedCookId" to UUID.randomUUID()),key) }.exceptionOrNull() is InvalidMealPlannerEvent)
        check(diaryFact(meal,key) && !diaryFact(meal,key) && !diaryFact(meal))
        check(first().path("completion").asString()=="EATEN" && first().path("confirmedLinkCount").intValue()==1)
        check(diaryFact(extra) && first().path("confirmedLinkCount").intValue()==2)
        val moved=meal+mapOf("factVersion" to 2,"eatenDate" to start.plusDays(1),"dayVersion" to 1,
            "previousDate" to start,"previousDayVersion" to 3)
        check(diaryFact(moved))
        check(runCatching { diaryFact(moved+("active" to false)) }.exceptionOrNull() is InvalidMealPlannerEvent)
        check(diaryFact(meal+mapOf("factVersion" to 3,"active" to false,"eatenDate" to start.plusDays(1),"dayVersion" to 2)))
        check(!diaryFact(moved) && first().path("completion").asString()=="EATEN")
        check(diaryFact(extra+mapOf("factVersion" to 2,"active" to false,"dayVersion" to 4)))
        check(first().path("completion").asString()=="PLANNED")
        val late=link(assignment)
        check(diaryFact(late+mapOf("factVersion" to 2,"active" to false,"dayVersion" to 6)))
        check(!diaryFact(late) && first().path("completion").asString()=="PLANNED")
        val session=UUID.randomUUID()
        val completed=mapOf("sessionId" to session,"version" to 3,"status" to "COMPLETED",
            "actualYield" to "1","completedAt" to start.toString()+"T01:00:00.123456Z")
        check(sessionFact(cook,completed) && !sessionFact(cook,completed))
        check(!sessionFact(cook,mapOf("sessionId" to session,"version" to 1,"status" to "IN_PROGRESS")))
        check(runCatching { sessionFact(cook,completed+("actualYield" to "2")) }.exceptionOrNull() is InvalidMealPlannerEvent)
        check(first().path("completion").asString()=="PLANNED")
        check(sessionFact(cook,completed+mapOf("actualYield" to "2","version" to 4)))
        check(first().path("nutrition").path("calories").asString().toBigDecimal().compareTo(25.toBigDecimal())==0)
        val old=link(read("plan-items/$item",caller="nutrition"))
        check(diaryFact(old))
        val query=mapOf("expectedRevision" to version())
        val alternative=call("$uri/items/$item/alternatives",query).path("personal").first()
        val body=query+("changes" to listOf(mapOf("action" to "REPLACE","itemId" to item,
            "selection" to alternative.path("selection"),"servingCount" to alternative.path("servingCount").asString())))
        val preview=call("$uri/changes",body)
        check(preview.path("warnings").any { it.asString()=="RELEASED_PORTION" })
        val result=call("$uri/changes",body+("confirmationDigest" to preview.path("confirmationDigest")))
        check(result.path("status").asString()=="APPLIED")
        val replacement=first()
        check(replacement.path("planItemId").asString()!=item && replacement.path("plannedCookId").asString()!=cook)
        read("planned-cooks/$cook",409)
        read("plan-items/$item",409,"nutrition")
        val changed=version()
        check(diaryFact(link(assignment)))
        check(diaryFact(old+mapOf("factVersion" to 2,"active" to false,"dayVersion" to 7)))
        check(sessionFact(cook,completed+mapOf("actualYield" to "3","version" to 5)))
        check(first()==replacement && version()==changed && first().path("completion").asString()=="PLANNED")
        check(call("$uri/days/$start/recalculation",mapOf("expectedRevision" to version()),503)
            .path("code").asString()=="NUTRITION_UNAVAILABLE")
        call("$uri/days/$start/recalculation/confirm",mapOf("expectedRevision" to version(),"previewId" to UUID.randomUUID(),
            "digest" to "none"),503)
        restore(uri,result)
        check(first().path("planItemId").asString()!=item && first().path("completion").asString()=="PLANNED")
        check(first().path("plannedCookId").asString()==cook)
    }
}
