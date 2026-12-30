package com.cookie.meal_planner

import com.cookie.meal_planner.messaging.MealPlannerDeletion
import io.nats.client.Nats
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.json.JsonMapper
import java.net.ServerSocket
import java.net.URI
import java.net.http.*
import java.nio.file.*
import java.time.*
import java.util.UUID
import java.util.concurrent.TimeUnit

@Testcontainers
@Tag("process-e2e")
class MealPlannerProcessE2eTest {
    @Container val pg=PostgreSQLContainer("postgres:18.6-alpine3.24")
    @Container val nats=GenericContainer("nats:2.14.6-alpine3.22").withCommand("-js").withExposedPorts(4222)
    private val processes=mutableListOf<Process>()
    private val http=HttpClient.newHttpClient()
    private val json=JsonMapper.builder().build()
    private val natsUrl get()="nats://"+nats.host+":"+nats.getMappedPort(4222)

    private fun until(label:String,limit:Long=60,test:()->Boolean) {
        val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(limit)
        while(!test()) {
            check(System.nanoTime()<deadline) { label }
            Thread.sleep(150)
        }
    }

    private fun start(mode:String,dir:Path,origin:String="",flags:List<String> = emptyList()):Pair<Process,String> {
        val port=ServerSocket(0).use { it.localPort }
        val url="http://127.0.0.1:$port"
        val options=listOf("mode=$mode","nats-url=$natsUrl","jwks-url=$origin/v1/auth/jwks",
            "fixture-origin=$origin","user-origin=$origin","recipe-origin=$origin")+flags
        val command=listOf(Path.of(System.getProperty("java.home"),"bin","java").toString(),"-Xmx192m","-jar",
            System.getProperty("planner.jar"),"--spring.profiles.active=test","--server.address=127.0.0.1",
            "--server.port=$port")+options.map { "--cookie.meal-planner.$it" }
        val file=dir.resolve("$mode-$port.log")
        val proc=ProcessBuilder(command).apply {
            environment().putAll(if(mode=="migrate") mapOf("SPRING_FLYWAY_URL" to pg.jdbcUrl,
                "SPRING_FLYWAY_USER" to pg.username,"SPRING_FLYWAY_PASSWORD" to pg.password)
            else mapOf("COOKIE_MEAL_PLANNER_DATABASE_URL" to pg.jdbcUrl,
                "COOKIE_MEAL_PLANNER_DATABASE_USER" to "meal_planner_app","COOKIE_MEAL_PLANNER_DATABASE_PASSWORD" to "test-only-runtime"))
        }.redirectErrorStream(true).redirectOutput(file.toFile()).start()
        processes+=proc
        if(mode=="migrate") check(proc.waitFor(60,TimeUnit.SECONDS) && proc.exitValue()==0) { Files.readString(file).takeLast(2600) }
        else until("startup $mode") {
            check(proc.isAlive) { Files.readString(file).takeLast(3200) }
            probe(url,"healthz")==200
        }
        return proc to url
    }

    private fun probe(url:String,path:String)=runCatching {
        http.send(HttpRequest.newBuilder(URI.create("$url/$path")).timeout(Duration.ofSeconds(2)).build(),
            HttpResponse.BodyHandlers.discarding()).statusCode()
    }.getOrNull()

    private fun stop(process:Process) {
        if(process.isAlive) check(process.destroyForcibly().waitFor(10,TimeUnit.SECONDS))
    }

    @Test fun recoverCommittedWeekAndDeleteAcrossRestarts(@TempDir dir:Path) {
        val admin=JdbcTemplate(DriverManagerDataSource(pg.jdbcUrl,pg.username,pg.password))
        admin.execute("CREATE ROLE meal_planner_app LOGIN PASSWORD 'test-only-runtime'")
        try {
            repeat(2) { start("migrate",dir) }
            val sql=JdbcTemplate(DriverManagerDataSource(pg.jdbcUrl,"meal_planner_app","test-only-runtime"))
            val scenario=GenerationScenario(pg.jdbcUrl,sql,dir)
            scenario.run { origin ->
                fun role(mode:String)=start(mode,dir,origin,scenario.flags())
                val (first,address)=role("api")
                until("first delivery proof") { probe(address,"readyz")==200 }
                until("local Pro projection") {
                    sql.queryForObject("SELECT count(*) FROM subscription_periods WHERE status='ACTIVE'",Long::class.java)==1L
                }
                scenario.processCheck(address) { configureTemplate("LUNCH","DINNER") }
                val (worker,workerUrl)=role("worker")
                until("automatic generation accepted") {
                    sql.queryForObject("SELECT count(*) FROM generation_jobs",Long::class.java)==1L
                }
                val command=UUID.randomUUID()
                val receipt=scenario.processCheckAndReturn(address,command)
                stop(first)
                val (_,again)=role("api")
                check(receipt==scenario.processCheckAndReturn(again,command))
                check(probe(workerUrl,"readyz")==200)
                check(probe(workerUrl,"v1/meal-plans?from=2026-01-01&to=2026-01-01")==404)
                scenario.processCheck(again) {
                    until("published generation") { status().path("status").asString()=="COMPLETED" }
                    check(status().path("notifyWhenReady").asBoolean())
                }
                stop(worker)
                check(sql.queryForObject("SELECT count(*) FROM active_plan_dates",Long::class.java)==7L)
                val event=sql.queryForObject("SELECT event_id FROM outbox_events WHERE published_at IS NULL LIMIT 1",UUID::class.java)!!
                sql.update("UPDATE outbox_events SET lease_token=gen_random_uuid(),lease_until=clock_timestamp()-interval '1 second'")
                Nats.connect(natsUrl).use { connection ->
                    val js=connection.jetStream()
                    val sub=connection.subscribe("cookie.events.meal.plan.notification.changed.v1")
                    connection.flush(Duration.ofSeconds(3))
                    val (publisher,_)=role("publisher")
                    val push=json.readTree(requireNotNull(sub.nextMessage(Duration.ofSeconds(12))).data)
                    check(push.path("producer").asString()=="meal_planner")
                    until("durable broker ACK") { sql.queryForObject("SELECT published_at IS NOT NULL FROM outbox_events WHERE event_id=?",
                        Boolean::class.java,event)==true }
                    stop(publisher)
                    val at=Instant.now().toString()
                    val profileSubject="cookie.events.user.profile.updated.v1"
                    // Independent producers can reuse an event ID. A profile must never suppress a deletion.
                    val sharedEventId=UUID.randomUUID()
                    val profile=json.writeValueAsBytes(mapOf("event_id" to sharedEventId,"event_type" to "user.profile.updated",
                        "event_version" to 1,"producer" to "user","aggregate_id" to scenario.owner,"aggregate_type" to "user",
                        "aggregate_version" to 2,"occurred_at" to at,"payload" to mapOf("userId" to scenario.owner,
                            "timezone" to "Asia/Vladivostok","changedFields" to listOf("timezone"))))
                    fun due()=sql.queryForObject("SELECT check_after<=clock_timestamp() FROM subscription_periods WHERE account_id=?",
                        Boolean::class.java,scenario.owner)==true
                    check(!due())
                    repeat(2) { js.publish(profileSubject,profile) }
                    until("profile update wakes the scheduler before the old deadline",10) { due() }
                    check(sql.queryForObject("SELECT count(*) FROM inbox_events WHERE event_type='user.profile.updated'",Long::class.java)==1L)
                    js.publish(profileSubject,"{}".toByteArray())
                    until("invalid profile quarantined",10) { sql.queryForObject("SELECT count(*) FROM message_quarantine",
                        Long::class.java)==1L }
                    check(probe(again,"readyz")==200)
                    val item=sql.queryForMap("SELECT * FROM plan_items LIMIT 1")
                    val session=UUID.randomUUID()
                    val dish=UUID.randomUUID()
                    fun publish(cooking:Boolean,version:Int,key:UUID=UUID.randomUUID()) {
                        val type=if(cooking) "recipe.cooking_session.changed" else "nutrition.plan_item_fact.changed"
                        val common=mapOf("accountId" to scenario.owner,"plannedCookId" to item["planned_cook_id"])
                        val payload=if(cooking) common+mapOf("sessionId" to session,"version" to version,
                            "status" to if(version==1) "IN_PROGRESS" else "CANCELLED")
                        else common+mapOf("mealId" to sharedEventId,"dishId" to dish,"planItemId" to item["plan_item_id"],
                            "factVersion" to version,"eatenDate" to "2026-12-17","dayVersion" to version,"active" to (version==1))
                        js.publish("cookie.events.$type.v1",json.writeValueAsBytes(mapOf("event_id" to key,
                            "event_version" to 1,"event_type" to type,"aggregate_version" to version,
                            "producer" to if(cooking) "recipe" else "nutrition","occurred_at" to at,
                            "aggregate_type" to if(cooking) "cooking_session" else "dish",
                            "aggregate_id" to if(cooking) session else dish,"payload" to payload)))
                    }
                    js.publish("cookie.events.recipe.cooking_session.changed.v1","{}".toByteArray())
                    for (cooking in listOf(true,false)) {
                        repeat(2) { publish(cooking,2,sharedEventId) }
                        publish(cooking,1)
                    }
                    until("facts committed and stale deliveries acknowledged",15) {
                        sql.queryForObject("SELECT count(*) FROM inbox_events WHERE event_type IN "+
                            "('recipe.cooking_session.changed','nutrition.plan_item_fact.changed')",Int::class.java)==4
                    }
                    check(sql.queryForObject("SELECT status FROM cook_session_facts",String::class.java)=="CANCELLED")
                    check(sql.queryForObject("SELECT active FROM diary_fact_links",Boolean::class.java)==false)
                    check(sql.queryForObject("SELECT count(*) FROM message_quarantine",Int::class.java)==2)
                    val deletion=json.writeValueAsBytes(mapOf("event_id" to sharedEventId,"event_type" to MealPlannerDeletion.TYPE,
                        "event_version" to 1,"producer" to "identity","aggregate_id" to scenario.owner,"aggregate_type" to "account",
                        "occurred_at" to at,"payload" to mapOf("accountId" to scenario.owner,"requestedAt" to at,
                            "deletionRequestId" to UUID.randomUUID())))
                    repeat(2) { js.publish(MealPlannerDeletion.SUBJECT,deletion) }
                    until("account erased") { sql.queryForObject("SELECT count(*) FROM account_tombstones",Long::class.java)==1L }
                    until("consumer drained") { connection.jetStreamManagement().getConsumerInfo("COOKIE_EVENTS",
                        MealPlannerDeletion.CONSUMER).let { it.numPending==0L && it.numAckPending==0L } }
                    scenario.status(404)
                    publish(false,3)
                    publish(true,3)
                    until("late facts acknowledged after erasure",15) {
                        sql.queryForObject("SELECT count(*) FROM inbox_events WHERE event_type IN "+
                            "('recipe.cooking_session.changed','nutrition.plan_item_fact.changed')",Int::class.java)==6
                    }
                    for(table in listOf("diary_fact_links","cook_session_facts","plans","planner_accounts","subscription_periods","outbox_events","generation_jobs","planner_commands")) {
                        check(sql.queryForObject("SELECT count(*) FROM $table",Long::class.java)==0L)
                    }
                    check(sql.queryForObject("SELECT count(*) FROM inbox_events WHERE event_type='account.deletion.requested'",Long::class.java)==1L)
                    js.publish(MealPlannerDeletion.SUBJECT,"{}".toByteArray())
                    until("quarantine blocks personal operations") { probe(again,"readyz")==503 }
                    val (_,restarted)=role("api")
                    check(probe(restarted,"readyz")==503)
                    check(sql.queryForObject("SELECT blocked FROM meal_planner_delivery_guard",Boolean::class.java)==true)
                }
            }
        } finally { processes.asReversed().forEach(::stop) }
    }
}
