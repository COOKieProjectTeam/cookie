package com.cookie.meal_planner

import com.cookie.meal_planner.persistence.*
import com.cookie.meal_planner.messaging.*
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.*
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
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
class GenerationScenario(private val jdbcUrl: String,private val sql: JdbcTemplate,private val dir: Path) {
    private val mapper = JsonMapper.builder().findAndAddModules().build()
    private val account=UUID.fromString("019a0000-0000-7000-8000-000000000044")
    private val internalKey=ECKeyGenerator(Curve.P_256).keyID("workload").generate()
    private val grantKey=ECKeyGenerator(Curve.P_256).keyID("planning").generate()
    private val key=ECKeyGenerator(Curve.P_256).keyID("identity").keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.ES256).generate()
    private val now=Instant.now()
    private val today=now.atZone(ZoneOffset.UTC).toLocalDate()
    private val start=today.plusDays(1)
    private val secret=UUID.randomUUID().toString()
    private val job=UUID.randomUUID()
    private val cycle=UUID.randomUUID()
    private val duty=mapOf("jobId" to job,"grantId" to UUID.randomUUID(),"cycleId" to cycle,
        "weekStart" to start.toString(),"weekEnd" to start.plusDays(6).toString())
    private val manifest=dir.resolve("periods.json")
    private val fixture=com.cookie.planning.fixture.Fixture(manifest,grantKey,Clock.systemUTC())
    private val client=HttpClient.newHttpClient()
    private lateinit var base: String
    private val token=SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType("at+jwt")).keyID(key.keyID).build(),
        JWTClaimsSet.Builder().issuer("https://api.cookie.app").audience("cookie-api").subject(account.toString())
            .issueTime(Date.from(now.minusSeconds(1))).expirationTime(Date.from(now.plusSeconds(180)))
            .jwtID(account.toString()).claim("sid",account.toString()).build()
    ).apply { sign(ECDSASigner(key)) }.serialize()
    private val calendar=mapOf("accountId" to account,"calendarRevision" to 3,"timezone" to "UTC",
        "openDay" to today.toString(),"closesAt" to start.atStartOfDay(ZoneOffset.UTC).toInstant().toString(),
        "nextTimezone" to "UTC","awaitingOpening" to false)
    private fun context(start:LocalDate): Any {
        val range=mapOf("low" to 100,"center" to 100,"high" to 100,"kind" to "RANGE")
        val upper=mapOf("high" to 100,"kind" to "UPPER_LIMIT")
        val targets=mapOf("outcome" to "CALCULATED","effectiveFrom" to today.toString(),"revision" to 1,
            "calories" to range,"proteinG" to upper,"fatG" to upper,"carbsG" to upper)
        val safety=mapOf("accountId" to account,"planningRevision" to 1,"restrictions" to emptyList<String>(),
            "allergies" to emptyList<String>(),"excludedIngredientIds" to emptyList<String>())
        val prefs=mapOf("planningRevision" to 1,"mealTemplate" to listOf("LUNCH","DINNER"),
            "excludedIngredientIds" to emptyList<String>(),"batchCookingPreference" to "FRESH")
        return mapOf("accountId" to account,"profileVersion" to 1,"planningRevision" to 1,"goalRevision" to 1,
            "overrideRevision" to 0,"contextDigest" to "v1","onboardingCompleted" to true,"calendar" to calendar,
            "safety" to safety,"dietPreferences" to emptyList<String>(),"preferences" to prefs,
            "days" to List(7) { i -> mapOf("localDate" to start.plusDays(i.toLong()).toString(),"targets" to targets,
                "cheatDay" to (i==6),"overrideRevision" to 0,"calendarState" to "FUTURE") })
    }

    private val serving = mapOf("value" to "1","unit" to "PIECE")
    private fun nutrition(kcal:Int) = mapOf("calories" to kcal.toString(),"proteinG" to "1","fatG" to "1",
        "carbsG" to "1","fiberG" to "1")
    private val vectors = mapOf("2" to nutrition(50),"4" to nutrition(100))
    private val ingredient=UUID.randomUUID()
    private val group=UUID.randomUUID()
    private val cards=List(16) { i ->
        val selection=mapOf("recipeId" to UUID.randomUUID(),"recipeVersion" to 1,"variantId" to UUID.randomUUID(),
            "excludedLineIds" to emptyList<String>(),"choiceSelections" to emptyList<String>(),"quantitySteps" to emptyList<String>())
        val policy=mapOf("allowed" to false,"maxElapsedHours" to 0,"storageMode" to "NONE",
            "conditions" to emptyList<String>(),"reheatingRequired" to false,"policyVersion" to 1,"reviewed" to true)
        val profile=mapOf("profileKey" to "verified","variantKey" to "standard","eligibleMealTypes" to listOf("LUNCH","DINNER"),
            "difficulty" to "EASY","activeSeconds" to 60,"totalSeconds" to 60,"mealPrep" to false,"allergensReviewed" to true,
            "confirmedAllergens" to emptyList<String>(),"verifiedRestrictions" to emptyList<String>(),
            "dietStyles" to emptyList<String>(),"distributionPolicy" to policy)
        mapOf("title" to "Test card $i","selection" to selection,"selectionDigest" to "card-$i","reviewDigest" to "review-$i",
            "profile" to profile,"baseServings" to 1,"serving" to serving,"allocations" to vectors,
            "ingredientIds" to listOf(ingredient),"preference" to "NONE","algorithm" to 1)
    }
    private fun batch(query: JsonNode): Any {
        val result=query.path("cooks").toList().map { item ->
            val count=item.path("requestedServings").intValue()
            val digest=item.path("selectionDigest").asString()
            val card=cards.single { it["selectionDigest"]==digest }
            val line=mapOf("lineId" to ingredient,"groupId" to group,"ingredientId" to ingredient,"profileId" to ingredient,
                "name" to "Example","state" to "RAW","input" to mapOf("numerator" to (100*count).toString(),
                    "denominator" to 1,"unit" to "G"),"nutritionPer100" to nutrition(50),
                "allergens" to emptyList<String>(),"sourceType" to "FIXED")
            mapOf("selectionDigest" to digest,"allocations" to vectors,"composition" to mapOf(
                "selection" to card["selection"],"baseServings" to 1,"requestedServings" to count,
                "basisYield" to mapOf("value" to count.toString(),"unit" to "PIECE"),"serving" to serving,
                "groups" to listOf(mapOf("groupId" to group,"name" to "Main")),"lines" to listOf(line),
                "steps" to listOf("Example"),"allergens" to emptyList<String>(),"nutritionTotal" to nutrition(count*50)))
        }
        return mapOf("revision" to "r1","items" to result)
    }

    fun run() {
        Files.writeString(dir.resolve("internal.json"),JWKSet(internalKey.toPublicJWK()).toString())
        Files.writeString(dir.resolve("grant.json"),JWKSet(grantKey.toPublicJWK()).toString())
        Files.writeString(dir.resolve("workload"),"synthetic-token")
        Files.write(manifest,mapper.writeValueAsBytes(listOf(mapOf("accountId" to account,"subscriptionPeriodId" to cycle,
            "revision" to 1,"active" to true,"validFrom" to now.toString(),"validUntil" to now.plusSeconds(345600).toString(),
            "assignments" to listOf(duty)))))
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/") { exchange ->
            val path=exchange.requestURI.path
            val result: Any=when {
                path=="/v1/auth/jwks" -> mapper.readTree(JWKSet(key.toPublicJWK()).toString())
                path=="/periods" -> fixture.periods()
                path=="/grant" -> mapOf("token" to fixture.issue(mapper.readTree(exchange.requestBody)))
                path.endsWith("/calendar") -> calendar
                path.endsWith("/context") -> context(LocalDate.parse(mapper.readTree(exchange.requestBody).path("weekStart").asString()))
                path.endsWith("/pins") -> mapOf("revision" to "r1","allowed" to
                    mapper.readTree(exchange.requestBody).path("cooks").toList().map { !revoked })
                path.endsWith("/candidates") -> mapOf("revision" to "r1","catalogEmpty" to false,"items" to cards)
                path.endsWith("/resolve") -> batch(mapper.readTree(exchange.requestBody))
                else -> error("Unexpected path $path")
            }
            val bytes=mapper.writeValueAsBytes(result)
            exchange.responseHeaders.set("Content-Type","application/json")
            exchange.sendResponseHeaders(200,bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val origin="http://127.0.0.1:"+server.address.port
        val prefix="--cookie.meal-planner."
        try {
            SpringApplicationBuilder(MealPlannerApplication::class.java).profiles("test").run(
                "--server.port=0","--spring.datasource.url=$jdbcUrl","--spring.datasource.username=meal_planner_app",
                "--spring.datasource.password=test-only-runtime",prefix+"messaging-enabled=false",
                prefix+"jwks-url=$origin/v1/auth/jwks",prefix+"fixture-origin=$origin",prefix+"fixture-credential=$secret",
                prefix+"user-origin=$origin",prefix+"recipe-origin=$origin",
                prefix+"user-workload-path="+dir.resolve("workload"),prefix+"recipe-workload-path="+dir.resolve("workload"),
                prefix+"workload-issuer=https://workers.test",prefix+"workload-jwks-path="+dir.resolve("internal.json"),
                prefix+"planning-jwks-path="+dir.resolve("grant.json"),prefix+"planning-issuer=https://planning.fixture.test"
            ).use { ctx ->
                base="http://127.0.0.1:"+(ctx as WebServerApplicationContext).webServer!!.port+"/v1"
                val worker=ctx.getBean(GenerationWorker::class.java)
                verify(worker)
            }
        } finally { server.stop(0) }
    }

    private fun call(path:String,body:Any?=null,code:Int=200,key:UUID=UUID.randomUUID(),method:String="POST"): JsonNode {
        val req=HttpRequest.newBuilder(URI.create(base+path)).header("Authorization","Bearer $token").timeout(Duration.ofSeconds(12))
        if(body!=null) req.header("Idempotency-Key",key.toString()).header("Content-Type","application/json")
            .method(method,HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body)))
        val response=client.send(req.build(),HttpResponse.BodyHandlers.ofString())
        check(response.statusCode()==code) { path+" "+response.statusCode()+" "+response.body().take(240) }
        return mapper.readTree(response.body())
    }

    private fun verify(worker: GenerationWorker) {
        val key=UUID.randomUUID()
        val endpoint="/meal-plan-generations"
        val initial=mapOf("mode" to "INITIAL")
        val accepted=call(endpoint,initial,202,key)
        check(accepted.path("jobId").asString()==job.toString())
        check(call(endpoint,initial,202,key)==accepted)
        call(endpoint,mapOf("mode" to "RETRY"),409,key)
        val first=worker.claim()!!
        check(worker.claim()==null)
        sql.update("UPDATE generation_jobs SET lease_until=now()-interval '1 second' WHERE job_id=?",job)
        val second=worker.claim()!!
        check(second.fence>first.fence && !worker.heartbeat(first))
        worker.process(first)
        worker.process(second)
        val status=call("$endpoint/$job")
        check(status.path("status").asString()=="COMPLETED") { status.toString() }
        val planId=status.path("resultPlanId").asString()
        val plan=call("/meal-plans/$planId")
        check(plan.path("days").size()==7 && plan.path("days").last().path("items").isEmpty)
        check(plan.path("week").path("coverageWarning").asBoolean())
        check(call("/meal-plans/by-date?date=$start").path("planId").asString()==planId)
        fun firstIntent()=sql.queryForObject("""SELECT count(*) FROM notification_intents
            WHERE account_id=? AND kind='FIRST_PLAN_READY' AND active""",Long::class.java,account)
        check(firstIntent()==0L)
        call("$endpoint/$job/notification",mapOf("enabled" to true),method="PUT")
        check(firstIntent()==1L)
        check(sql.queryForObject("SELECT count(*) FROM outbox_events WHERE account_id=?",Long::class.java,account)!!>=1)
        purchases(planId)
        val approved=call("/meal-plans/$planId/approve",mapOf("expectedRevision" to 1))
        check(approved.path("revision").longValue()==2L)
        call("/meal-plans/$planId/approve",mapOf("expectedRevision" to 1),409)
        call(endpoint,mapOf("mode" to "REGENERATE","planId" to planId,"expectedRevision" to 2,
            "confirmDiscardChanges" to true),409)
        edits(planId)
        reserves(planId)
        diary(planId)
        fun renew(revision:Int,from:Instant) {
            Files.write(manifest,mapper.writeValueAsBytes(listOf(mapOf("accountId" to account,
                "subscriptionPeriodId" to UUID.randomUUID(),"revision" to revision,"validFrom" to from.toString(),
                "validUntil" to now.plusSeconds(864000).toString(),"active" to true,"assignments" to listOf(duty)))))
        }
        renew(2,now)
        check(call("/meal-plans/$planId").path("week").path("renewalConfirmed").asBoolean())
        check(call(endpoint,initial,202,key)==accepted)
        sql.update("UPDATE subscription_periods SET valid_until=valid_from+interval '1 millisecond' WHERE account_id=?",account)
        renew(3,now.plusMillis(2))
        call("/meal-plans/$planId",code=404)
        call(endpoint,initial,409,key)
        check(firstIntent()==0L)
    }

    @Volatile private var revoked=false
    private fun purchases(plan:String) {
        val path="/meal-plan-ingredients/preview"
        val first=UUID.fromString(plan)
        val next=UUID.randomUUID()
        val second=start.plusDays(7)
        fun input(from:LocalDate,to:LocalDate,both:Boolean=false,revision:Int=1)=mapOf(
            "from" to from,"to" to to,"planVersions" to listOfNotNull(
                mapOf("planId" to first,"revision" to 1),
                if(both) mapOf("planId" to next,"revision" to revision) else null))
        val one=input(start,start)
        check(call(path,one).path("ingredients").single().path("displayAmount").asString()=="200")
        check(call(path,input(start.plusDays(6),start.plusDays(6))).path("ingredients").isEmpty)
        check(call(path,input(start,second),409).path("details").path("unknownDates").asString()==second.toString())
        revoked=true
        check(call(path,one,409).path("code").asString()=="RECIPE_REVOKED")
        check(call("/meal-plans/$plan").path("days").first().path("items").first().path("availability").asString()=="BLOCKED")
        revoked=false
        check(call("/meal-plans/$plan").path("freshness").asString()=="CURRENT")

        // Two separate published weeks, same recipe IDs, independent batches.
        val manager=org.springframework.jdbc.datasource.DataSourceTransactionManager(requireNotNull(sql.dataSource))
        org.springframework.transaction.support.TransactionTemplate(manager).executeWithoutResult {
            sql.update("""INSERT INTO plans VALUES(?,?,?,1,?,?,'DRAFT',1,now(),'v1','r1')""",account,next,cycle,second,second.plusDays(6))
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
        val preview=call(path,span)
        check(preview.path("coverageWarning").asBoolean())
        check(preview.path("ingredients").single().path("displayAmount").asString()=="1600")
        check(preview.path("cooks").size()==16)
        val cook=preview.path("cooks").first().path("plannedCookId").asString()
        val skip=mapOf("plannedCookId" to cook,"groupId" to group)
        check(call(path,span+("excludedGroups" to listOf(skip))).path("ingredients").single().path("displayAmount").asString()=="1500")
        check(call(path,span+("excludedCookIds" to listOf(cook))).path("cooks").size()==15)
        call(path,input(start,second,true,2),409)
        check(call("/meal-plans/$plan").path("week").path("status").asString()=="DRAFT")
    }

    private fun edits(plan: String) {
        val path="/meal-plans/$plan"
        fun first()=call(path).path("days").first().path("items").first()
        val old=first()
        val id=old.path("planItemId").asString()
        val uri="$path/items/$id"
        val list=call("$uri/alternatives",mapOf("expectedRevision" to 2))
        check(list.path("personal").size()>0)
        val key=UUID.randomUUID()
        val intent=mapOf("expectedRevision" to 2,"mode" to "SHUFFLE")
        val shuffled=call("$uri/replace",intent,key=key)
        check(shuffled.path("revision").longValue()==3L)
        check(call("$uri/replace",intent,key=key)==shuffled)
        call("$uri/replace",intent,409)
        check(first().path("plannedCookId")!=old.path("plannedCookId"))
        val change=shuffled.path("changeId").asString()
        val undo=call("$path/changes/$change/undo",mapOf("expectedRevision" to 3))
        check(undo.path("revision").longValue()==4L)
        val restored=first()
        check(restored.path("plannedCookId")!=old.path("plannedCookId"))
        val item=restored.path("planItemId").asString()
        val resize=mapOf("expectedRevision" to 4,"changes" to listOf(
            mapOf("itemId" to item,"action" to "RESIZE","servingCount" to "2")))
        val preview=call("$path/changes",resize)
        check(preview.path("status").asString()=="PROPOSAL" && first()==restored)
        call("$path/changes",resize+("confirmationDigest" to "stale"),409)
        val applied=call("$path/changes",resize+("confirmationDigest" to preview.path("confirmationDigest").asString()))
        check(applied.path("revision").longValue()==5L && first().path("servingCount").asString()=="2")
        val settings=mapOf("expectedRevision" to 5,"additionalAllergies" to listOf("MILK"))
        call("$path/settings",settings+("additionalAllergies" to listOf("UNKNOWN")),400,method="PATCH")
        call("$path/settings",settings,method="PATCH")
        check(call(path).path("week").path("revision").longValue()==6L)
        val current=first().path("planItemId").asString()
        val alt=call("$path/items/$current/alternatives",mapOf("expectedRevision" to 6)).path("personal").first()
        val manual=mapOf("expectedRevision" to 6,"mode" to "MANUAL","selection" to alt.path("selection"),
            "servingCount" to alt.path("servingCount").asString())
        val barrier=java.util.concurrent.CyclicBarrier(2)
        val pending=List(2) {
            java.util.concurrent.CompletableFuture.supplyAsync {
                val req=HttpRequest.newBuilder(URI.create("$base$path/items/$current/replace"))
                    .header("Authorization","Bearer $token").header("Idempotency-Key",UUID.randomUUID().toString())
                    .header("Content-Type","application/json").timeout(Duration.ofSeconds(15))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(manual))).build()
                barrier.await(10,java.util.concurrent.TimeUnit.SECONDS)
                client.send(req,HttpResponse.BodyHandlers.ofString()).statusCode()
            }
        }
        check(pending.map { it.join() }.sorted()==listOf(200,409))
        check(call(path).path("week").path("revision").longValue()==7L)
    }

    private fun internal(path:String,body:Any,delegated:Boolean,code:Int=200,caller:String="recipe",method:String=if(delegated)"POST" else "PUT"):JsonNode {
        val auth=SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType("workload+jwt")).keyID("workload").build(),
            JWTClaimsSet.Builder().issuer("https://workers.test").audience("meal_planner").subject(caller)
                .issueTime(Date.from(now.minusSeconds(1))).expirationTime(Date.from(now.plusSeconds(180))).build()
        ).apply { sign(ECDSASigner(internalKey)) }.serialize()
        val req=HttpRequest.newBuilder(URI.create(base.removeSuffix("/v1")+"/internal/v1/"+path))
            .header("Authorization","Bearer $auth").timeout(Duration.ofSeconds(8))
            .header("Content-Type","application/json").method(method,HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body)))
        if(delegated) req.header("X-Cookie-User-Token",token)
        val result=client.send(req.build(),HttpResponse.BodyHandlers.ofString())
        check(result.statusCode()==code) { path+" "+result.statusCode()+" "+result.body().take(240) }
        return mapper.readTree(result.body())
    }

    private fun reserves(planId:String) {
        val uri="/meal-plans/$planId"
        fun first()=call(uri).path("days").first().path("items").first()
        val item=first()
        val id=item.path("plannedCookId").asString()
        val startPath="planned-cooks/$id/start-reservations"
        val early=UUID.randomUUID()
        val attempt=UUID.randomUUID()
        fun body(target:UUID)=mapOf("accountId" to account,"attemptId" to target)
        val abort=mapOf("accountId" to account,"plannedCookId" to id,"outcome" to "ABORTED")
        val session=UUID.randomUUID()
        val commit=abort+mapOf("sessionId" to session,"outcome" to "COMMITTED")
        fun decide(target:UUID,b:Any,code:Int=200)=internal("cook-start-attempts/$target/decision",b,false,code)
        decide(early,commit,409)
        repeat(2) { decide(early,abort) }
        internal(startPath,body(early),true,409)
        internal(startPath,body(attempt),true,403,"nutrition")
        repeat(2) { internal(startPath,body(attempt),true) }
        check(call(uri).path("cooks").any { it.path("status").asString()=="RESERVED" })
        call("$uri/settings",mapOf("expectedRevision" to 7,"excludedIngredientIds" to listOf(ingredient)),409,method="PATCH")
        call("$uri/items/"+item.path("planItemId").asString()+"/replace",mapOf("mode" to "SHUFFLE","expectedRevision" to 7),409)
        repeat(2) { decide(attempt,commit) }
        decide(attempt,abort,409)
        val completed=mapOf("accountId" to account,"sessionId" to session,"version" to 3,"status" to "COMPLETED",
            "actualYield" to "1","completedAt" to "2026-12-14T01:00:00Z")
        repeat(2) { internal("planned-cooks/$id/session",completed,false) }
        internal("planned-cooks/$id/session",completed+("actualYield" to "2"),false,409)
        internal("planned-cooks/$id/session",completed+("version" to 2),false)
        val cook=call(uri).path("cooks").single { it.path("plannedCookId").asString()==id }
        check(cook.path("sessionVersion").longValue()==3L && cook.path("actualYield").asString()=="1")
        val second=call(uri).path("days").first().path("items").last().path("plannedCookId").asString()
        call("$uri/settings",mapOf("expectedRevision" to 9,"excludedIngredientIds" to listOf(ingredient)),method="PATCH")
        internal("planned-cooks/$second/start-reservations",body(UUID.randomUUID()),true,409)
    }

    private fun diary(plan:String) {
        val uri="/meal-plans/$plan"
        fun current()=call(uri)
        fun first()=current().path("days").first().path("items").last()
        fun version()=current().path("week").path("revision").longValue()
        val item=first().path("planItemId").asString()
        val path="plan-items/$item/diary-reservations"
        val change=mapOf("changes" to listOf(mapOf("action" to "REMOVE","itemId" to item)))
        fun remove(code:Int)=call("$uri/changes",change+("expectedRevision" to version()),code)
        fun reserve(id:UUID,code:Int=200)=internal(path,mapOf("accountId" to account,"attemptId" to id),true,code,"nutrition")
        fun settle(id:UUID,body:Any,code:Int=200)=internal("diary-attempts/$id/decision",body,false,code,"nutrition")
        val early=UUID.randomUUID()
        val base=mapOf("accountId" to account,"planItemId" to item)
        val abort=base+("outcome" to "ABORTED")
        settle(early,abort)
        reserve(early,409)
        val dishes=List(2) { UUID.randomUUID() }
        val meal=UUID.randomUUID()
        dishes.forEachIndexed { index,dish ->
            val id=UUID.randomUUID()
            val assignment=reserve(id)
            check(assignment.path("planItemId").asString()==item)
            check(first().path("completion").asString()=="PENDING")
            remove(409)
            val commit=base+mapOf("outcome" to "COMMITTED","mealId" to meal,"dishId" to dish,"eatenDate" to start,
                "dayVersion" to index+1,"factVersion" to 1)
            repeat(2) { settle(id,commit) }
            settle(id,abort,409)
            check(first().path("confirmedLinkCount").intValue()==index+1)
        }
        fun fact(dish:UUID,input:Any,code:Int=200)=internal("diary-fact-links/$dish",input,false,code,"nutrition")
        val moved=base+mapOf("mealId" to meal,"factVersion" to 2,"active" to true,"eatenDate" to start.plusDays(1),
            "dayVersion" to 1,"previousDate" to start,"previousDayVersion" to 3)
        fact(dishes[0],moved)
        fact(dishes[0],moved+("active" to false),409)
        fact(dishes[0],base+mapOf("mealId" to meal,"factVersion" to 3,"active" to false,"eatenDate" to start.plusDays(1),"dayVersion" to 2))
        fact(dishes[0],moved)
        check(first().path("confirmedLinkCount").intValue()==1)
        remove(409)
        fact(dishes[1],base+mapOf("mealId" to meal,"factVersion" to 2,"active" to false,"eatenDate" to start,"dayVersion" to 4))
        check(first().path("confirmedLinkCount").intValue()==0)
        check(current().path("week").path("status").asString()=="APPROVED")
        check(remove(200).path("status").asString()=="PROPOSAL")
        check(call("$uri/days/$start/recalculation",mapOf("expectedRevision" to version()),503)
            .path("code").asString()=="NUTRITION_UNAVAILABLE")
        call("$uri/days/$start/recalculation/confirm",mapOf("expectedRevision" to version(),"previewId" to UUID.randomUUID(),
            "digest" to "none"),503)
    }
}
