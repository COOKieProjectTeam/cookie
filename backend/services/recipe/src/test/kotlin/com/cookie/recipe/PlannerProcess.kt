package com.cookie.recipe

import com.cookie.recipe.client.generated.model.RecipeCandidate
import org.flywaydb.core.Flyway
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.json.JsonMapper
import java.net.*
import java.net.http.*
import java.nio.file.Path
import java.time.*
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Recipe runs on its integration JVM, Meal Planner in a second JVM with its own PostgreSQL. */
internal class PlannerProcess(private val keys: Path,private val issuer:String,private val jwksPort:Int) {
    private val postgres=PostgreSQLContainer("postgres:18.6-alpine3.24")
    private val mapper=JsonMapper.builder().findAndAddModules().build()
    private val port=ServerSocket(0).use { it.localPort }
    val origin="http://127.0.0.1:$port"
    private val http=HttpClient.newHttpClient()
    private var process:Process?=null
    private lateinit var sql:JdbcTemplate
    private val plan=UUID.randomUUID()
    private val cook=UUID.randomUUID()

    private val confirming=CountDownLatch(1)
    private val release=CountDownLatch(1)

    fun failConfirmation():Boolean {
        if (confirming.count==0L) return false
        confirming.countDown()
        release.await(5,TimeUnit.SECONDS)
        return true
    }

    fun start() {
        postgres.start()
        val ds=DriverManagerDataSource(postgres.jdbcUrl,postgres.username,postgres.password)
        sql=JdbcTemplate(ds)
        sql.execute("CREATE ROLE meal_planner_app LOGIN PASSWORD 'test-only-runtime'")
        val directory=Path.of("../meal_planner/src/main/resources/db/migration").toAbsolutePath().normalize()
        Flyway.configure().locations("filesystem:$directory").dataSource(ds).load().migrate()
        sql.update("UPDATE meal_planner_delivery_guard SET checked_at=clock_timestamp()")
        val prefix="--cookie.meal-planner."
        val child=ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
            "-Xmx192m","-jar",System.getProperty("planner.jar"),"--spring.profiles.active=test","--server.port=$port",
            "--server.address=127.0.0.1","--spring.datasource.url="+postgres.jdbcUrl,
            "--spring.datasource.username=meal_planner_app","--spring.datasource.password=test-only-runtime",
            prefix+"messaging-enabled=false",prefix+"jwks-url=http://127.0.0.1:$jwksPort/v1/auth/jwks",
            prefix+"workload-issuer=$issuer",prefix+"workload-jwks-path=$keys")
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.INHERIT).start()
        process=child
        val req=HttpRequest.newBuilder(URI.create("$origin/healthz")).timeout(Duration.ofSeconds(2)).build()
        repeat(300) {
            check(child.isAlive) { "Planner JVM stopped" }
            if (runCatching { http.send(req,HttpResponse.BodyHandlers.discarding()).statusCode() }.getOrNull()==200) return
            Thread.sleep(200)
        }
        error("Planner startup timeout")
    }

    private fun seed(a:UUID,card:RecipeCandidate) {
        TransactionTemplate(DataSourceTransactionManager(sql.dataSource!!)).executeWithoutResult {
            val cycle=UUID.randomUUID()
            val start=LocalDate.now(ZoneOffset.UTC).plusDays(1)
            sql.update("INSERT INTO planner_accounts(account_id) VALUES(?)",a)
            sql.update("INSERT INTO subscription_periods VALUES(?,?,now(),now()+interval '8 days',1,'ACTIVE')",a,cycle)
            sql.update("""INSERT INTO planning_cycles(account_id,cycle_id,period_id,anchor_date,zone_id,status)
                VALUES(?,?,?,?,'UTC','ACTIVE')""",a,cycle,cycle,start)
            sql.update("""INSERT INTO plans(account_id,plan_id,cycle_id,week_index,start_date,end_date,status,revision,context_digest,recipe_revision)
                VALUES(?,?,?,0,?,?,'PUBLISHED',1,'ctx','r')""",a,plan,cycle,start,start.plusDays(6))
            sql.update("INSERT INTO plan_revisions VALUES(?,?,1,'GENERATE','v1')",a,plan)
            val amount=card.serving.value.toBigDecimal()
            val unit=card.serving.unit.value
            sql.update("""INSERT INTO planned_cooks VALUES (?,?,?,?,?,?,?::jsonb,?,?,'{}',?,1,?,?,?,'PLANNED')""",
                a,plan,cook,cook,card.selection.recipeId,card.selection.recipeVersion,mapper.writeValueAsString(card.selection),
                card.selectionDigest,card.reviewDigest,card.baseServings,amount,unit,amount)
            repeat(7) { i ->
                val day=UUID.randomUUID()
                val date=start.plusDays(i.toLong())
                sql.update("INSERT INTO plan_days VALUES(?,?,?,?,?,?,'ORDINARY')",a,plan,day,start,date,i)
                sql.update("INSERT INTO active_plan_dates VALUES(?,?,?,?)",a,date,plan,day)
                if(i==0) sql.update("""INSERT INTO plan_items VALUES(?,?,?,?,?,'LUNCH',0,?,?,1,?,'{}')""",
                    a,plan,UUID.randomUUID(),day,cook,amount,unit,amount)
            }
        }
    }

    fun checkStart(user:UUID,recipeApi:URI,card:RecipeCandidate,token:String,owner:JdbcTemplate,
                   starts:com.cookie.recipe.persistence.PlannedStarts) {
        seed(user,card)
        val key=UUID.randomUUID()
        val recipe=card.selection.recipeId
        val path="/v1/recipes/$recipe/cooking-sessions"
        fun send(p:String,body:Any,id:UUID,status:Int,duplicate:Boolean=false):tools.jackson.databind.JsonNode {
            val req=HttpRequest.newBuilder(recipeApi.resolve(p)).header("Authorization","Bearer $token")
                .header("Content-Type","application/json").header("Idempotency-Key",id.toString()).timeout(Duration.ofSeconds(20))
                .apply { if(duplicate) header("Idempotency-Key",UUID.randomUUID().toString()) }
                .method(if (p.endsWith("/step")) "PATCH" else "POST",
                    HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body))).build()
            val result=http.send(req,HttpResponse.BodyHandlers.ofString())
            check(result.statusCode()==status) { "Expected $status, received "+result.statusCode()+" "+result.body().take(240) }
            return mapper.readTree(result.body())
        }
        owner.update("UPDATE recipe_delivery_guard SET checked_at=clock_timestamp()")
        val body=mapOf("selection" to card.selection,"servings" to 1,"plannedCookId" to cook)
        send(path,body,key,400,duplicate=true)
        send(path,body+("servings" to 2),UUID.randomUUID(),409)
        check(sql.queryForObject("SELECT state FROM cook_start_reservations WHERE planned_cook_id=?",String::class.java,cook)=="ABORTED")
        // Lose the first confirmation after reserve. A concurrent retry must wait for the owner decision.
        val failedKey=UUID.randomUUID()
        val failure=CompletableFuture.supplyAsync { send(path,body,failedKey,503) }
        val pending=try {
            check(confirming.await(10,TimeUnit.SECONDS))
            send(path,body,failedKey,409)
        } finally { release.countDown() }
        val rejected=failure.get(15,TimeUnit.SECONDS)
        val repeated=send(path,body,failedKey,503)
        check(send(path,body+("servings" to 2),failedKey,409).text("code")=="IDEMPOTENCY_CONFLICT")
        val ordinary=send(path,body-"plannedCookId",UUID.randomUUID(),201).id("sessionId")
        val blockedKey=UUID.randomUUID()
        repeat(2) {
            val conflict=send(path,body,blockedKey,409)
            check(conflict.text("code")=="ACTIVE_SESSION_EXISTS")
            check(conflict.path("details").id("sessionId")==ordinary)
            check(conflict.path("details").text("actions")=="RESUME,CANCEL")
        }
        send("/v1/cooking-sessions/$ordinary/cancel",mapOf("version" to 1),UUID.randomUUID(),200)
        val afterCancel=send(path,body,blockedKey,409)
        check(afterCancel.text("code")=="ACTIVE_SESSION_EXISTS" && afterCancel.path("details").id("sessionId")==ordinary)
        val started=send(path,body,key,201)
        val id=started.id("sessionId")
        fun settled()=owner.queryForObject("""SELECT next_attempt_at IS NULL AND reported_version=1
            FROM planned_start_attempts WHERE account_id=? AND session_id=?""",Boolean::class.java,user,id)==true
        check(settled())
        check(sql.queryForObject("SELECT status FROM plans WHERE plan_id=?",String::class.java,plan)=="PUBLISHED")
        check(send(path,body,UUID.randomUUID(),409).text("code")=="PLANNED_COOK_USED")
        val session="/v1/cooking-sessions/$id"
        val move=mapOf("version" to 1,"currentStepIndex" to 1)
        val stepKey=UUID.randomUUID()
        val step=send("$session/step",move,stepKey,200)
        check(step.path("version").longValue()==2L && send("$session/step",move,stepKey,200)==step)
        org.junit.jupiter.api.Assertions.assertAll(
            { check(pending.text("code")=="START_PENDING" && pending.path("details").text("plannedStartState")=="PENDING") },
            { check(listOf(rejected,repeated).all { it.text("code")=="PLANNER_UNAVAILABLE" &&
                it.path("details").text("plannedStartState")=="ABORTED" }) },
            { check(afterCancel.path("details").text("plannedStartState")=="ABORTED") },
            { check(settled()) { "Local progress scheduled delivery" } },
        )
        // A delivery queued by an older Recipe instance must drain without forwarding a step.
        owner.update("UPDATE planned_start_attempts SET next_attempt_at=now() WHERE account_id=? AND session_id=?",user,id)
        starts.recover()
        check(settled())
        check(sql.queryForObject("SELECT version FROM cook_session_facts WHERE session_id=?",Long::class.java,id)==1L)
        send("$session/cancel",mapOf("version" to 2),UUID.randomUUID(),200)
        val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(25)
        while(sql.queryForObject("SELECT status FROM planned_cooks WHERE planned_cook_id=?",String::class.java,cook)!="CANCELLED") {
            check(System.nanoTime()<deadline) { "Session cancellation was not delivered" }
            Thread.sleep(200)
        }
        check(sql.queryForObject("SELECT version FROM cook_session_facts WHERE session_id=?",Long::class.java,id)==3L)
        check(sql.queryForObject("SELECT revision FROM plans WHERE plan_id=?",Long::class.java,plan)==3L)
        stop()
        val replay=send(path,body,key,200)
        check(replay.id("sessionId")==id && replay.text("status")=="CANCELLED")
    }

    private fun stop() {
        process?.let { it.destroy(); if (!it.waitFor(5,TimeUnit.SECONDS)) it.destroyForcibly().waitFor() }
        process=null
    }
    fun close() { stop(); postgres.stop() }
}
