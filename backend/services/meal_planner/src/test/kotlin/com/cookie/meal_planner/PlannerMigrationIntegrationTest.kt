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

@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("integration")
class PlannerMigrationIntegrationTest {
    private val mapper = JsonMapper.builder().findAndAddModules().build()
    private lateinit var owner: JdbcTemplate
    private lateinit var db: MealPlannerDatabase
    private val sql get() = db.jdbc

    @BeforeAll
    fun migrate() {
        val admin = DriverManagerDataSource(pg.jdbcUrl,pg.username,pg.password)
        owner = JdbcTemplate(admin)
        owner.execute("CREATE ROLE meal_planner_app LOGIN PASSWORD 'test-only-runtime'")
        val flyway = Flyway.configure().dataSource(admin).load()
        flyway.migrate()
        flyway.validate()
        check(flyway.migrate().migrationsExecuted==0)
        val ds = DriverManagerDataSource(pg.jdbcUrl,"meal_planner_app","test-only-runtime")
        db = MealPlannerDatabase(JdbcTemplate(ds),TransactionTemplate(DataSourceTransactionManager(ds)))
        check(!db.ready())
        owner.update("UPDATE meal_planner_delivery_guard SET checked_at=clock_timestamp()")
        check(db.ready())
    }

    private val start = LocalDate.parse("2026-12-14")
    private fun seed(a:UUID, plan:UUID, days:Int=7, withCook:Boolean=false) = db.forAccount(a,true) {
        val period = UUID.randomUUID()
        val cycle = UUID.randomUUID()
        sql.update("INSERT INTO planner_accounts(account_id) VALUES(?)",a)
        sql.update("INSERT INTO subscription_periods VALUES(?,?,now(),now()+interval '8 days',1,'ACTIVE')",a,period)
        sql.update("""INSERT INTO planning_cycles(account_id,cycle_id,period_id,anchor_date,zone_id,status)
            VALUES(?,?,?,?,'Europe/Moscow','ACTIVE')""",a,cycle,period,start)
        sql.update("""INSERT INTO plans(account_id,plan_id,cycle_id,week_index,start_date,end_date,status,revision,context_digest,recipe_revision)
            VALUES(?,?,?,0,?,?,'DRAFT',1,'ctx','r')""",a,plan,cycle,start,start.plusDays(6))
        sql.update("INSERT INTO plan_revisions VALUES(?,?,1,'GENERATE','v1')",a,plan)
        repeat(days) { index ->
            val day = UUID.randomUUID()
            val date = start.plusDays(index.toLong())
            sql.update("INSERT INTO plan_days VALUES(?,?,?,?,?,?,'ORDINARY')",a,plan,day,start,date,index)
            sql.update("INSERT INTO active_plan_dates VALUES(?,?,?,?)",a,date,plan,day)
            if (withCook && index==0) {
                val cook = cook(a,plan,"3",2)
                for (i in 0..1) item(a,plan,day,cook,i,"1.5",2)
            }
        }
        cycle
    }

    private fun cook(a: UUID,plan: UUID,servings: String,size: Int): UUID = UUID.randomUUID().also { id ->
        sql.update("""INSERT INTO planned_cooks VALUES (?,?,?,?,?,9000000000,'{}','s','r','{}',6,?,?,'PIECE',?,'PLANNED')""",
            a,plan,id,id,UUID.randomUUID(),servings.toBigDecimal(),size,servings.toBigDecimal()*size.toBigDecimal())
    }

    private fun item(a:UUID,plan:UUID,day:UUID,cook:UUID,i:Int,count:String,size:Int) {
        sql.update("""INSERT INTO plan_items VALUES(?,?,?,?,?,?,?,?, 'PIECE',?,?,'{}')""",
            a,plan,UUID.randomUUID(),day,cook,if(i==0) "LUNCH" else "DINNER",i,size,count.toBigDecimal(),
            count.toBigDecimal()*size.toBigDecimal())
    }

    @Test fun permissionsAndGuard() {
        for (statement in listOf("UPDATE account_tombstones SET deleted_at=now()","DELETE FROM account_tombstones",
            "TRUNCATE planner_accounts","UPDATE planner_commands SET result='{}'","DROP TABLE generation_jobs",
            "DELETE FROM flyway_schema_history")) assertThrows<DataAccessException> { sql.execute(statement) }
        owner.execute("GRANT UPDATE ON planner_commands TO meal_planner_app")
        try { check(!db.ready()) } finally { owner.execute("REVOKE UPDATE ON planner_commands FROM meal_planner_app") }
        val account = UUID.randomUUID()
        val monitor=com.cookie.meal_planner.observability.PlannerMetrics(db)
        owner.execute("UPDATE meal_planner_delivery_guard SET blocked=true")
        try {
            monitor.sample()
            check(db.metrics.get("cookie.meal_planner.delivery.blocked").gauge().value()==1.0)
            check(assertThrows<MealPlannerFailure> { db.forAccount(account) {} }.status==503)
        } finally { owner.execute("UPDATE meal_planner_delivery_guard SET blocked=false") }
        check(db.ready())
        monitor.sample()
        check(db.metrics.get("cookie.meal_planner.delivery.blocked").gauge().value()==0.0)
    }

    @Test fun hiddenAccountIsNotProofOfErasure() {
        val account=UUID.randomUUID()
        seed(account,UUID.randomUUID())
        owner.execute("ALTER POLICY planner_account_read ON planner_accounts USING (false)")
        try {
            check(sql.queryForObject("SELECT meal_planner_erased(?)",Boolean::class.java,account)==false) {
                "RLS hid an account from the erasure check"
            }
            check(!db.ready())
        } finally { owner.execute("ALTER POLICY planner_account_read ON planner_accounts USING (true)") }
        check(db.ready())
    }

    @Test fun fullWeekAndExactSQL() {
        val a = UUID.randomUUID()
        val plan = UUID.randomUUID()
        assertThrows<RuntimeException> { seed(a,plan,6) }
        seed(a,plan,withCook=true)
        val day = sql.queryForObject("SELECT day_id FROM plan_days WHERE plan_id=? AND day_index=1",UUID::class.java,plan)!!
        assertThrows<DataAccessException> { cook(a,plan,"1.50",2) }
        assertThrows<DataAccessException> { db.forAccount(a,true) { item(a,plan,day,cook(a,plan,"1",1),0,"0.5",1) } }
        assertThrows<DataAccessException> { cook(UUID.randomUUID(),plan,"2",2) }
        assertThrows<RuntimeException> { db.forAccount(a,true) { cook(a,plan,"2",2) } }
        db.transactions.executeWithoutResult { tx ->
            val maximum = cook(a,plan,"9999",1000000)
            check(sql.queryForObject("SELECT expected_yield FROM planned_cooks WHERE planned_cook_id=?",Long::class.java,maximum)==9999000000L)
            tx.setRollbackOnly()
        }
        check(sql.update("DELETE FROM planner_accounts WHERE account_id=?",a)==0)
        erase(a)
        for (table in listOf("planner_accounts","planning_cycles","plan_days","plans","plan_items","active_plan_dates",
            "subscription_periods","plan_revisions","planned_cooks","planner_commands")) {
            check(sql.queryForObject("SELECT count(*) FROM $table WHERE account_id=?",Long::class.java,a)==0L)
        }
        check(assertThrows<MealPlannerFailure> { seed(a,plan) }.status==404)
        assertThrows<DataAccessException> { sql.update("INSERT INTO planner_accounts(account_id) VALUES(?)",a) }
    }

    private fun erase(a: UUID) {
        val consumer = MealPlannerDeletion(db,mapper)
        val body = mapper.writeValueAsBytes(mapOf("event_id" to UUID.randomUUID(),"event_version" to 1,
            "event_type" to MealPlannerDeletion.TYPE,"producer" to "identity","aggregate_type" to "account",
            "aggregate_id" to a,"occurred_at" to Instant.now().toString(),"payload" to mapOf("accountId" to a,
                "deletionRequestId" to UUID.randomUUID(),"requestedAt" to Instant.now().toString())))
        check(consumer.handle(MealPlannerDeletion.SUBJECT,body))
        check(!consumer.handle(MealPlannerDeletion.SUBJECT,body))
    }

    @Test fun ownCalendarRequiresActiveProEvenAfterReplay() {
        val account = UUID.fromString("019a0000-0000-7000-8000-000000000022")
        val other = UUID.fromString("019a0000-0000-7000-8000-000000000033")
        val plan = UUID.randomUUID()
        seed(account,plan)
        val seededPeriod=sql.queryForObject("SELECT period_id FROM subscription_periods WHERE account_id=?",UUID::class.java,account)
        val secret = UUID.randomUUID().toString()
        val key = ECKeyGenerator(Curve.P_256).keyID("identity").keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.ES256).generate()
        fun token(subject: UUID): String {
            val now = Instant.now()
            return SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType("at+jwt")).keyID(key.keyID).build(),
                JWTClaimsSet.Builder().issuer("https://api.cookie.app").audience("cookie-api").subject(subject.toString())
                    .issueTime(Date.from(now.minusSeconds(1))).expirationTime(Date.from(now.plusSeconds(120)))
                    .jwtID(other.toString()).claim("sid",account.toString()).claim("isPro",true).build()
            ).apply { sign(ECDSASigner(key)) }.serialize()
        }
        val allowed = java.util.concurrent.atomic.AtomicBoolean(true)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/") { exchange ->
            val body = when (exchange.requestURI.path) {
                "/v1/auth/jwks" -> JWKSet(key.toPublicJWK()).toString().toByteArray()
                "/periods" -> {
                    check(exchange.requestHeaders.getFirst("Authorization") == "Bearer $secret")
                    mapper.writeValueAsBytes(listOf(account,other).map { who ->
                        mapOf("accountId" to who,"subscriptionPeriodId" to (if(who==account) seededPeriod else who),"active" to allowed.get(),
                            "revision" to 1,"assignments" to emptyList<String>(),
                            "validFrom" to Instant.now().minusSeconds(10).toString(),
                            "validUntil" to Instant.now().plusSeconds(120).toString())
                    })
                }
                else -> error("unknown fixture path")
            }
            exchange.responseHeaders.set("Content-Type","application/json")
            exchange.sendResponseHeaders(200,body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        val origin = "http://127.0.0.1:"+server.address.port
        try {
            SpringApplicationBuilder(MealPlannerApplication::class.java).profiles("test").run(
                "--server.port=0","--spring.datasource.url="+pg.jdbcUrl,"--spring.datasource.username=meal_planner_app",
                "--spring.datasource.password=test-only-runtime","--cookie.meal-planner.messaging-enabled=false",
                "--cookie.meal-planner.jwks-url=$origin/v1/auth/jwks","--cookie.meal-planner.fixture-origin=$origin",
                "--cookie.meal-planner.fixture-credential=$secret"
            ).use { ctx ->
                val client = HttpClient.newHttpClient()
                val base = "http://127.0.0.1:"+(ctx as WebServerApplicationContext).webServer!!.port
                fun get(jwt:String,path:String="/v1/meal-plans/by-date?date=$start",code:Int=200): String {
                    val result = client.send(HttpRequest.newBuilder(URI.create(base+path))
                        .header("Authorization","Bearer $jwt").GET().build(),HttpResponse.BodyHandlers.ofString())
                    check(result.statusCode()==code) { result.statusCode().toString()+" "+result.body() }
                    return result.body()
                }
                val owned = token(account)
                get(owned,"/healthz")
                get(owned,"/readyz",503) // Workload trust is deliberately absent in this fixture.
                get("invalid",code=401)
                check(mapper.readTree(get(owned)).path("planId").asString()==plan.toString())
                val empty = get(token(other))
                check(plan.toString() !in empty && "NO_PLAN" in empty)
                allowed.set(false)
                get(owned,code=403)
                allowed.set(true)
                erase(account)
                get(owned,code=404)
            }
        } finally { server.stop(0) }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings=["CONTEXT","PUBLISH","ROLLOVER","STORAGE","EXCLUSIONS","ZONE"])
    fun periodFencing(checkpoint:String, @org.junit.jupiter.api.io.TempDir dir: java.nio.file.Path) {
        owner.update("UPDATE meal_planner_delivery_guard SET checked_at=clock_timestamp()")
        GenerationScenario(pg.jdbcUrl,sql,dir,checkpoint).run()
    }

    @Test fun firstWeekThroughHttpAndLeaseRecovery(@org.junit.jupiter.api.io.TempDir dir: java.nio.file.Path) {
        owner.update("UPDATE meal_planner_delivery_guard SET checked_at=clock_timestamp()")
        GenerationScenario(pg.jdbcUrl,sql,dir).run()
    }

    companion object {
        @Container @JvmStatic val pg = PostgreSQLContainer("postgres:18.6-alpine3.24")
    }
}
