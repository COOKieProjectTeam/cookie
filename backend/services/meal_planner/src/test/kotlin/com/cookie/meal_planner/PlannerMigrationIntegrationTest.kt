package com.cookie.meal_planner

import com.cookie.meal_planner.persistence.*
import com.cookie.meal_planner.application.PlanningEntitlementProvider
import com.cookie.meal_planner.generated.model.GenerationNotificationInput
import com.cookie.meal_planner.security.IdentityTokens
import com.cookie.meal_planner.security.PlanningAccess
import com.cookie.meal_planner.transport.MealPlansController
import com.cookie.meal_planner.transport.PlanAvailability
import com.cookie.meal_planner.worker.PlanningScheduler
import com.cookie.meal_planner.integration.PlanningSources
import com.cookie.user.client.generated.model.PlanningCalendar
import com.cookie.platform.web.security.IdentityAccessTokenVerifier
import org.springframework.mock.web.MockHttpServletRequest
import com.cookie.meal_planner.application.PlanningPeriod
import com.cookie.meal_planner.application.ProStatus
import com.cookie.meal_planner.config.MealPlannerProperties
import com.cookie.meal_planner.messaging.*
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.*
import org.mockito.Mockito.*
import io.nats.client.PublishOptions
import io.nats.client.api.PublishAck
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
        Flyway.configure().dataSource(admin).target("13").load().migrate()
        val ds = DriverManagerDataSource(pg.jdbcUrl,"meal_planner_app","test-only-runtime")
        db = MealPlannerDatabase(JdbcTemplate(ds),TransactionTemplate(DataSourceTransactionManager(ds)))
        owner.update("UPDATE meal_planner_delivery_guard SET checked_at=clock_timestamp()")
        val existing=UUID.randomUUID()
        val oldPlan=UUID.randomUUID()
        seed(existing,oldPlan,withCook=true)
        val old=sql.queryForMap("SELECT * FROM plan_items WHERE account_id=? LIMIT 1",existing)
        val session=UUID.randomUUID()
        sql.update("""INSERT INTO cook_start_reservations VALUES(?,?,?,?,?,'COMMITTED',now(),now())""",
            existing,UUID.randomUUID(),old["planned_cook_id"],oldPlan,session)
        sql.update("INSERT INTO cook_session_facts VALUES(?,?,3,'COMPLETED',6,now())",existing,session)
        sql.update("UPDATE planned_cooks SET status='COMPLETED',version=version+1 WHERE account_id=?",existing)
        sql.update("INSERT INTO diary_reservations VALUES(?,?,?,?,'RESERVED')",
            existing,UUID.randomUUID(),oldPlan,old["plan_item_id"])
        sql.update("INSERT INTO diary_fact_links VALUES(?,?,?,?,?,2,?,true,'{}')",
            existing,oldPlan,old["plan_item_id"],UUID.randomUUID(),UUID.randomUUID(),start)
        val flyway = Flyway.configure().dataSource(admin).load()
        flyway.migrate()
        flyway.validate()
        check(flyway.migrate().migrationsExecuted==0)
        check(sql.queryForObject("""SELECT count(*) FROM plan_items
            WHERE account_id=? AND skipped_at IS NULL AND serving_count=1.5 AND planned_amount=3""",Int::class.java,existing)==2)
        check(sql.queryForObject("SELECT planned_cook_id FROM cook_session_facts WHERE session_id=? AND version=3",
            UUID::class.java,session)==old["planned_cook_id"])
        check(sql.queryForObject("SELECT plan_item_id FROM diary_fact_links WHERE account_id=? AND active",
            UUID::class.java,existing)==old["plan_item_id"])
        check(owner.queryForObject("SELECT count(*) FROM legacy_assignment_decisions",Int::class.java)==2)
        assertThrows<DataAccessException> { sql.execute("SELECT * FROM legacy_assignment_decisions") }
        erase(existing)
        check(owner.queryForObject("SELECT count(*) FROM legacy_assignment_decisions",Int::class.java)==0)
        owner.update("UPDATE meal_planner_delivery_guard SET checked_at=NULL")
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
            VALUES(?,?,?,0,?,?,'PUBLISHED',1,'ctx','r')""",a,plan,cycle,start,start.plusDays(6))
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

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings=["blocked","publish","release","interrupt"])
    fun outboxIsolation(failure:String) {
        val account=UUID.randomUUID()
        val plan=UUID.randomUUID()
        val cycle=seed(account,plan)
        val broker=mock(MealPlannerBroker::class.java, RETURNS_DEEP_STUBS)
        val jet=broker.connection().jetStream()
        val ack=mock(PublishAck::class.java)
        doReturn(MealPlannerBroker.STREAM).`when`(ack).getStream()
        val publisher=PlannerOutboxPublisher(db,broker,com.cookie.meal_planner.config.MealPlannerProperties().apply {
            mode="publisher"
        })
        val ids=List(2) { UUID.randomUUID() }
        val sent=mutableListOf<UUID>()
        doAnswer { invocation ->
            val id=UUID.fromString(invocation.getArgument<PublishOptions>(2).messageId)
            if (id in ids) sent.add(id)
            if (id==ids.first()) when(failure) {
                "publish" -> throw java.io.IOException()
                "interrupt" -> throw InterruptedException()
                "release" -> owner.execute("REVOKE UPDATE(published_at) ON outbox_events FROM meal_planner_app")
            }
            if (id==ids.last() && failure=="release")
                owner.execute("GRANT UPDATE(published_at) ON outbox_events TO meal_planner_app")
            ack
        }.`when`(jet).publish(anyString(),any(ByteArray::class.java),any(PublishOptions::class.java))
        try {
            val job=UUID.randomUUID()
            sql.update("""INSERT INTO generation_jobs(account_id,job_id,cycle_id,week_index,week_start,kind,state,
                grant_id,grant_revision,algorithm_version,seed,result_plan_id,result_revision,completed_at)
                VALUES(?,?,?,0,?,'INITIAL','COMPLETED',gen_random_uuid(),1,'fixture',1,?,1,now())""",
                account,job,cycle,start,plan)
            val intent=UUID.randomUUID()
            sql.update("""INSERT INTO notification_intents VALUES(?,?,?,'FIRST_PLAN_READY','cycle',2,true,
                now(),now()+interval '1 hour')""",account,intent,job)
            ids.forEachIndexed { index,id ->
                sql.update("""INSERT INTO outbox_events(account_id,event_id,intent_id,revision,envelope,next_attempt_at)
                    VALUES(?,?,?,?,'{"payload":{"active":true}}',now()-interval '1 day'+? * interval '1 minute')""",
                    account,id,intent,index+1,index)
            }
            if (failure=="blocked") owner.update("UPDATE meal_planner_delivery_guard SET blocked=true")
            publisher.poll()
            if (failure=="interrupt") {
                check(Thread.interrupted() && sent==ids.take(1))
            } else if (failure=="blocked") {
                check(sent.isEmpty())
            } else {
                check(sent==ids)
                check(sql.queryForObject("SELECT published_at IS NOT NULL FROM outbox_events WHERE event_id=?",
                    Boolean::class.java,ids.last())==true)
                check(sql.queryForObject("SELECT published_at IS NULL AND (lease_token IS NOT NULL OR next_attempt_at>now()) FROM outbox_events WHERE event_id=?",
                    Boolean::class.java,ids.first())==true)
            }
        } finally {
            Thread.interrupted()
            owner.execute("GRANT UPDATE(published_at) ON outbox_events TO meal_planner_app")
            owner.update("UPDATE meal_planner_delivery_guard SET blocked=false,checked_at=clock_timestamp()")
            erase(account)
        }
    }

    @Test fun firstWeekOptInClosesAtStartOfSecondPlanDay() {
        val account=UUID.randomUUID()
        val plan=UUID.randomUUID()
        val job=UUID.randomUUID()
        val cycle=seed(account,plan)
        try {
            val cutoff=start.plusDays(1).atStartOfDay(ZoneId.of("Europe/Moscow")).toInstant()
            val ready=cutoff.minusSeconds(90000)
            sql.update("UPDATE subscription_periods SET valid_from=?,valid_until=? WHERE account_id=?",
                java.sql.Timestamp.from(ready),java.sql.Timestamp.from(cutoff.plusSeconds(86400)),account)
            sql.update("""INSERT INTO generation_jobs(account_id,job_id,cycle_id,week_index,week_start,kind,state,
                grant_id,grant_revision,algorithm_version,seed,result_plan_id,result_revision,completed_at)
                VALUES(?,?,?,0,?,'INITIAL','COMPLETED',gen_random_uuid(),1,'fixture',1,?,1,?)""",
                account,job,cycle,start,plan,java.sql.Timestamp.from(ready))

            val clock=mock(Clock::class.java)
            doReturn(cutoff.minusSeconds(1)).`when`(clock).instant()
            val notifications=PlannerNotifications(db,mapper,clock)
            val jobs=GenerationJobs(db,notifications,clock)
            val tokens=mock(IdentityTokens::class.java)
            doReturn(IdentityAccessTokenVerifier.Principal(account,cutoff.plusSeconds(120)))
                .`when`(tokens).authenticate("identity")
            val request=MockHttpServletRequest().apply { addHeader("Authorization","Bearer identity") }
            val access=PlanningAccess(tokens,PlanningEntitlementProvider(db::currentPeriod),clock,jobs,db,request)
            val controller=MealPlansController(null,mock(PlanAvailability::class.java),mock(PlanningScheduler::class.java),
                jobs,PlannerCommands(db,mapper),notifications,db,access,PlanRepository(db,mapper))
            fun notify(enabled:Boolean,key:UUID=UUID.randomUUID()) =
                controller.setMealPlanGenerationNotification(job,key,GenerationNotificationInput(enabled)).body!!
            fun count(table:String)=sql.queryForObject("SELECT count(*) FROM $table WHERE account_id=?",
                Long::class.java,account)

            val consent=UUID.randomUUID()
            val receipt=notify(true,consent)
            check(receipt.enabled && jobs.job(account,job).notify)
            check(sql.queryForObject("SELECT expires_at FROM notification_intents WHERE job_id=?",
                java.sql.Timestamp::class.java,job)!!.toInstant()==cutoff)
            doReturn(cutoff).`when`(clock).instant()
            check(!notify(false).enabled)
            check(notify(true,consent)==receipt)
            val failure=assertThrows<MealPlannerFailure> { notify(true) }
            check(failure.status==409 && failure.code=="NOTIFICATION_UNAVAILABLE")
            check(!jobs.job(account,job).notify)
            check(count("outbox_events")==2L && count("planner_commands")==2L)
            check(sql.queryForObject("SELECT NOT active AND revision=2 FROM notification_intents WHERE job_id=?",
                Boolean::class.java,job)==true)
        } finally { erase(account) }
    }

    @Test fun rejectsMalformedPreferenceArrays() {
        val account=UUID.randomUUID()
        sql.update("INSERT INTO planner_accounts(account_id) VALUES(?)",account)
        try {
            for (value in listOf("ARRAY[NULL]::uuid[]","ARRAY[[gen_random_uuid()]]")) {
                assertThrows<DataAccessException> {
                    sql.update("""INSERT INTO planner_preferences
                        (account_id,revision,meal_template,avoided_ingredients,batch_cooking_preference)
                        VALUES(?,2,ARRAY['LUNCH','DINNER'],$value,'FRESH')""",account)
                }
            }
        } finally { erase(account) }
    }

    @Test fun permissionsAndGuard() {
        for (statement in listOf("UPDATE account_tombstones SET deleted_at=now()","DELETE FROM account_tombstones",
            "TRUNCATE planner_accounts","UPDATE plan_items SET planned_amount=1","UPDATE planner_commands SET result='{}'","DROP TABLE generation_jobs",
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

    @Test fun readinessRejectsWeakenedTombstonePoliciesAndDefaultGrants() {
        for (statement in listOf(
            "ALTER POLICY planner_account_insert ON planner_accounts WITH CHECK (true)",
            "ALTER POLICY planner_account_erase ON planner_accounts USING (true OR EXISTS(SELECT FROM account_tombstones))",
            "ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT ALL ON TABLES TO meal_planner_app",
        )) {
            TransactionTemplate(DataSourceTransactionManager(requireNotNull(owner.dataSource))).executeWithoutResult { tx ->
                tx.setRollbackOnly()
                owner.execute(statement)
                check(owner.queryForObject("SELECT meal_planner_privileges_ok('meal_planner_app')",Boolean::class.java)==false) { statement }
            }
        }
    }

    private fun projection(at: Instant, jobs: GenerationJobs): ProAccessProjection =
        ProAccessProjection(db,jobs,Clock.fixed(at,ZoneOffset.UTC),MealPlannerProperties().apply {
            fixtureOrigin = "http://127.0.0.1"
        })

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(longs=[0,1,432_000_000_000_000])
    fun reorderedAccessSnapshotsDistinguishRepurchaseFromRenewal(startShiftNanos:Long) {
        val account=UUID.randomUUID()
        val plan=UUID.randomUUID()
        val cycle=seed(account,plan,withCook=true)
        try {
            val first=db.forAccount(account) { requireNotNull(db.currentPeriod(account)) }
            val now=first.validFrom.plus(Duration.ofDays(6))
            val clock=Clock.fixed(now,ZoneOffset.UTC)
            val jobs=GenerationJobs(db,PlannerNotifications(db,mapper,clock),clock)
            val projected=projection(now,jobs)
            val commands=PlannerCommands(db,mapper)
            val edit=commands.intent(account,UUID.randomUUID(),"EDIT",plan)
            db.forAccount(account,true) {
                commands.save(edit,jobs.revise(account,plan,"PUBLISHED","EDIT"))
            }
            // The new access can start before the old paid-through date if a revocation was missed.
            val latest=first.copy(subscriptionPeriodId=UUID.randomUUID(),revision=3,
                validFrom=first.validFrom.plusNanos(startShiftNanos),validUntil=first.validUntil.plus(Duration.ofDays(30)))
            check(latest.validFrom<first.validUntil)
            projected.accept(latest)
            projected.accept(first.copy(revision=2,status=ProStatus.REVOKED))
            projected.accept(latest)
            check(projected.period(account)==latest)
            db.forAccount(account) {
                val row=sql.queryForMap("SELECT status,revision FROM plans WHERE account_id=? AND plan_id=?",account,plan)
                if (startShiftNanos==0L) {
                    check(jobs.active(account)?.get("cycle_id")==cycle)
                    check(row["status"]=="PUBLISHED" && row["revision"]==2L)
                    check(commands.replay(edit,Long::class.java)==2L)
                } else {
                    check(row["status"]=="ARCHIVED" && row["revision"]==3L) { "Repurchase retained previous menu" }
                    check(jobs.active(account)==null)
                    check(sql.queryForList("SELECT FROM active_plan_dates WHERE account_id=?",account).isEmpty())
                    val failure=assertThrows<MealPlannerFailure> { commands.replay(edit,Long::class.java) }
                    check(failure.code=="SUBSCRIPTION_CHANGED")
                }
            }
        } finally { erase(account) }
    }

    @Test fun delayedContinuousRenewalPreservesEditedPlan() {
        val account = UUID.randomUUID()
        val plan = UUID.randomUUID()
        val cycle = seed(account,plan)
        try {
            val now = Instant.now()
            val until = now.plusSeconds(864000)
            val access = db.forAccount(account) { requireNotNull(db.currentPeriod(account)) }
                .copy(subscriptionPeriodId=UUID.randomUUID(),validUntil=until,revision=2)
            fun jobs(at:Instant):GenerationJobs {
                val clock=Clock.fixed(at,ZoneOffset.UTC)
                return GenerationJobs(db,PlannerNotifications(db,mapper,clock),clock)
            }
            projection(now,jobs(now)).accept(access)
            db.forAccount(account,true) { jobs(now).revise(account,plan,"PUBLISHED","EDIT") }
            val late=jobs(until)
            assertThrows<MealPlannerFailure> { late.requireCoverage(access) }
            val renewed=access.copy(revision=4,subscriptionPeriodId=UUID.randomUUID(),validUntil=until.plusSeconds(5000))
            val projected=projection(until,late)
            check(account !in projected.dueAccounts())
            check(projected.claimDue(account)==null)
            projected.accept(access.copy(revision=3,status=ProStatus.EXPIRED))
            projected.accept(renewed)
            projected.accept(renewed)
            projected.accept(access.copy(revision=3,status=ProStatus.REVOKED))
            check(projected.period(account)==renewed)
            assertThrows<MealPlannerFailure> { projected.accept(renewed.copy(status=ProStatus.REVOKED)) }
            check(late.active(account)?.get("cycle_id")==cycle) { "Delayed renewal lost the cycle" }
            check(sql.queryForObject("SELECT revision FROM plans WHERE plan_id=? AND status='PUBLISHED'",
                Long::class.java,plan)==2L)
        } finally { erase(account) }
    }

    @Test fun onlyDueAccountsAreClaimedOnceAndNeverAfterExpiryOrDeletion() {
        val now=Instant.parse("2026-12-14T01:00:00.123456789Z")
        val clock=Clock.fixed(now,ZoneOffset.UTC)
        val jobs=GenerationJobs(db,PlannerNotifications(db,mapper,clock),clock)
        val projected=projection(now,jobs)
        val first=PlanningPeriod(UUID.randomUUID(),UUID.randomUUID(),now,now.plusSeconds(600),1,ProStatus.ACTIVE)
        val later=first.copy(accountId=UUID.randomUUID(),validFrom=now.plusSeconds(60))
        val expired=first.copy(accountId=UUID.randomUUID(),validFrom=now.minusSeconds(1),validUntil=now)
        val revoked=first.copy(accountId=UUID.randomUUID(),status=ProStatus.REVOKED)
        val snapshots=listOf(first,later,expired,revoked)
        val accounts=snapshots.map { it.accountId }
        snapshots.forEach(projected::accept)
        check(projected.dueAccounts().filter { it in accounts }==listOf(first.accountId))
        val claims=List(2) { java.util.concurrent.CompletableFuture.supplyAsync { projected.claimDue(first.accountId) } }
        check(claims.mapNotNull { it.get() }==listOf(first))
        projected.accept(first)
        check(projected.dueAccounts().none { it in accounts })
        check(projection(now.plusSeconds(60),jobs).dueAccounts().intersect(accounts.toSet())==
            setOf(first.accountId,later.accountId))
        check(projection(first.validUntil,jobs).dueAccounts().none { it in accounts })
        check(db.forAccount(first.accountId) { db.currentPeriod(first.accountId)==first })
        val prod=ProAccessProjection(db,jobs,clock,MealPlannerProperties())
        check(assertThrows<MealPlannerFailure> { prod.period(first.accountId) }.status==503)
        accounts.forEach(::erase)
        check(assertThrows<MealPlannerFailure> { projected.accept(first.copy(revision=2)) }.status==404)
    }

    @Test fun withdrawalBeforeFirstJobFencesOlderGrant() {
        val now = Instant.now()
        val jobs = GenerationJobs(db, PlannerNotifications(db, mapper, Clock.systemUTC()), Clock.systemUTC())
        val active = PlanningPeriod(UUID.randomUUID(), UUID.randomUUID(),
            now.minusSeconds(30), now.plusSeconds(86400), 1, ProStatus.ACTIVE)
        val projected=projection(now,jobs)
        projected.accept(active)
        projected.accept(active.copy(status=ProStatus.REVOKED, revision=2))
        projected.accept(active)
        val error = assertThrows<MealPlannerFailure> { db.forAccount(active.accountId) { jobs.checkCurrent(active) } }
        check(error.code=="INPUT_CHANGED")
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(longs=[0,123456123,123456999,999999999])
    fun futurePeriodIsNotAWithdrawal(nanos:Long) {
        verifyPeriodBoundary(nanos,0)
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(longs=[1,1000,1000000000])
    fun realGapClosesCycle(gapNanos:Long) {
        verifyPeriodBoundary(123456999,gapNanos)
    }

    private fun verifyPeriodBoundary(nanos:Long,gapNanos:Long) {
        val now = Instant.parse("2026-12-14T01:00:00Z").plusNanos(nanos)
        val current = PlanningPeriod(UUID.randomUUID(), UUID.randomUUID(),
            now.minusSeconds(60), now.plusSeconds(3600), 1, ProStatus.ACTIVE)
        val effectiveAt=current.validUntil.plusNanos(gapNanos)
        val next=current.copy(subscriptionPeriodId=UUID.randomUUID(),revision=2,
            validFrom=if (gapNanos==0L) current.validFrom else effectiveAt,validUntil=now.plusSeconds(7200))
        fun jobs(time:Instant):GenerationJobs {
            val clock=Clock.fixed(time, ZoneOffset.UTC)
            return GenerationJobs(db,PlannerNotifications(db,mapper,clock),clock)
        }
        val before=jobs(now)
        projection(now,before).accept(current)
        db.forAccount(current.accountId,true) { before.waitForProfile(current) }
        val cycle=before.active(current.accountId)?.get("cycle_id") as UUID
        val futurePurchase=next.copy(validFrom=effectiveAt)
        assertThrows<MealPlannerFailure> { projection(now,before).accept(futurePurchase) }
        check(before.active(current.accountId)?.get("period_id")==current.subscriptionPeriodId)
        val after=jobs(effectiveAt)
        projection(effectiveAt,after).accept(next)
        val active=after.active(current.accountId)
        if (gapNanos==0L) {
            check(active?.get("period_id")==next.subscriptionPeriodId)
            check(active["cycle_id"]==cycle)
        } else {
            check(active==null)
        }
        val version=sql.queryForObject("SELECT state_version FROM planner_accounts WHERE account_id=?",
            Long::class.java,current.accountId)
        check(version==if (gapNanos==0L) 1L else 2L)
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
        val cycle=seed(account,plan)
        sql.update("""INSERT INTO generation_jobs(account_id,job_id,cycle_id,week_index,week_start,kind,state,
            grant_id,grant_revision,algorithm_version,seed,result_plan_id,result_revision,completed_at)
            VALUES(?,?,?,0,?,'INITIAL','COMPLETED',gen_random_uuid(),1,'fixture',1,?,1,now())""",
            account,UUID.randomUUID(),cycle,start,plan)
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
        val server = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/") { exchange ->
            val body = when (exchange.requestURI.path) {
                "/v1/auth/jwks" -> JWKSet(key.toPublicJWK()).toString().toByteArray()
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
                fun get(jwt:String,path:String="/v1/meal-plans?from=$start&to=$start",code:Int=200): String {
                    val result = client.send(HttpRequest.newBuilder(URI.create(base+path))
                        .header("Authorization","Bearer $jwt").GET().build(),HttpResponse.BodyHandlers.ofString())
                    check(result.statusCode()==code) { result.statusCode().toString()+" "+result.body() }
                    return result.body()
                }
                val projection=ctx.getBean(ProAccessProjection::class.java)
                val ownedAccess=requireNotNull(projection.period(account)).copy(revision=2,validUntil=Instant.now().plusSeconds(120))
                projection.accept(ownedAccess)
                projection.accept(ownedAccess.copy(accountId=other,subscriptionPeriodId=UUID.randomUUID()))
                val owned = token(account)
                get(owned,"/healthz")
                get(owned,"/readyz",503) // Workload trust is deliberately absent in this fixture.
                get("invalid",code=401)
                check(mapper.readTree(get(owned)).path("plans").single().path("week").path("planId").asString()==plan.toString())
                val empty = get(token(other))
                check(plan.toString() !in empty && "NO_PLAN" in empty)
                projection.accept(ownedAccess.copy(status=ProStatus.REVOKED,revision=3))
                get(owned,code=403)
                projection.accept(ownedAccess.copy(revision=4,validFrom=Instant.now()))
                erase(account)
                get(owned,code=404)
            }
        } finally { server.stop(0) }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings=["CONTEXT","PUBLISH","ROLLOVER","STORAGE","EXCLUSIONS","ZONE",
        "WAITING","LARGE","INTERNAL","FRESH","TRAVEL","AUTH","FRACTION","KEY","TRACE","RECALC","PROFILE","PRESENTATION","BACKOFF","EXPIRY"])
    fun periodFencing(checkpoint:String, @org.junit.jupiter.api.io.TempDir dir: java.nio.file.Path) {
        owner.update("UPDATE meal_planner_delivery_guard SET checked_at=clock_timestamp()")
        GenerationScenario(pg.jdbcUrl,sql,dir,checkpoint).run()
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings=["CANCEL_REMOVE","CANCEL_RETRY","LATE_COMPLETION","STALE_COMPLETION","PURCHASE_TODAY"])
    fun sharedCookAcrossDays(checkpoint:String, @org.junit.jupiter.api.io.TempDir dir: java.nio.file.Path) {
        owner.update("UPDATE meal_planner_delivery_guard SET checked_at=clock_timestamp()")
        GenerationScenario(pg.jdbcUrl,sql,dir,checkpoint).run()
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings=["SKIP","GRID","SHARED_LINKS"])
    fun assignmentAndPortions(checkpoint:String, @org.junit.jupiter.api.io.TempDir dir: java.nio.file.Path) {
        owner.update("UPDATE meal_planner_delivery_guard SET checked_at=clock_timestamp()")
        GenerationScenario(pg.jdbcUrl,sql,dir,checkpoint).run()
    }

    @Test fun firstWeekThroughHttpAndLeaseRecovery(@org.junit.jupiter.api.io.TempDir dir: java.nio.file.Path) {
        owner.update("UPDATE meal_planner_delivery_guard SET checked_at=clock_timestamp()")
        GenerationScenario(pg.jdbcUrl,sql,dir).run()
    }

    @Test fun profileSignalMovesFifthDayToTenInTheNextEffectiveZone() {
        val account=UUID.randomUUID()
        val plan=UUID.randomUUID()
        val cycle=seed(account,plan)
        val dayTwo=Instant.parse("2026-12-15T09:00:00Z")
        val close=Instant.parse("2026-12-15T21:00:00Z")
        val due=Instant.parse("2026-12-18T00:00:00Z")
        val moscow="Europe/Moscow"
        val east="Asia/Vladivostok"
        val updates=PlannerCalendarUpdates(db,mapper,Clock.fixed(dayTwo,ZoneOffset.UTC))
        fun event(revision:Long,field:String)=mapper.writeValueAsBytes(mapOf(
            "event_id" to UUID.randomUUID(),"event_type" to "user.profile.updated","event_version" to 1,
            "aggregate_id" to account,"aggregate_version" to revision,"aggregate_type" to "user",
            "producer" to "user","occurred_at" to dayTwo,
            "payload" to mapOf("userId" to account,"timezone" to east,"changedFields" to listOf(field))))
        fun jobs(at:Instant):GenerationJobs {
            val clock=Clock.fixed(at,ZoneOffset.UTC)
            return GenerationJobs(db,PlannerNotifications(db,mapper,clock),clock)
        }
        fun isDue(at:Instant)=account in projection(at,jobs(at)).dueAccounts()
        fun schedule(now:Instant, calendar:PlanningCalendar, duringRead:()->Unit={}) {
            val jobs=jobs(now)
            val access=projection(now,jobs)
            val period=requireNotNull(access.claimDue(account))
            val sources=mock(PlanningSources::class.java)
            doAnswer { duringRead(); calendar }.`when`(sources).calendar(period)
            val scheduler=PlanningScheduler(db,jobs,PlannerCommands(db,mapper),access,sources,
                MealPlannerProperties(),Clock.fixed(now,ZoneOffset.UTC))
            check(scheduler.schedulePeriod(period)==null)
        }
        try {
            sql.update("""UPDATE subscription_periods SET valid_from='2026-12-13T10:00Z',valid_until='2027-01-15T10:00Z',
                check_after='2026-12-18T07:00Z' WHERE account_id=?""",account)
            sql.update("UPDATE planning_cycles SET next_due_at='2026-12-18T07:00Z' WHERE cycle_id=?",cycle)
            sql.update("""INSERT INTO generation_jobs(account_id,job_id,cycle_id,week_index,week_start,kind,state,
                grant_id,grant_revision,algorithm_version,seed,result_plan_id,result_revision,completed_at)
                VALUES(?,?,?,0,?,'INITIAL','COMPLETED',gen_random_uuid(),1,'fixture',1,?,1,'2026-12-13T11:00Z')""",
                account,UUID.randomUUID(),cycle,start,plan)
            updates.handle(event(1,"locale"))
            check(!isDue(due))
            val signal=event(2,"timezone")
            check(updates.handle(signal) && !updates.handle(signal))
            check(isDue(dayTwo))
            val pinned=PlanningCalendar(account,2,moscow,start.plusDays(1),
                close.minusSeconds(86400).atOffset(ZoneOffset.UTC),close.atOffset(ZoneOffset.UTC),east,false)
            // A newer change arriving during the HTTP call must not lose its earlier wake-up.
            val race=assertThrows<MealPlannerFailure> {
                schedule(dayTwo,pinned.copy(nextTimezone=moscow)) { updates.handle(event(3,"assessmentInputs")) }
            }
            check(race.code=="INPUT_CHANGED" && isDue(dayTwo))
            schedule(dayTwo,pinned)
            check(jobs(dayTwo).active(account)?.get("zone_id")==moscow)
            updates.handle(event(2,"timezone"))
            check(!isDue(close.minusSeconds(1)) && isDue(close))
            schedule(close,PlanningCalendar(account,3,east,start.plusDays(2),close.atOffset(ZoneOffset.UTC),
                OffsetDateTime.parse("2026-12-16T14:00Z"),east,false))
            check(!isDue(due.minusSeconds(1)) && isDue(due))
            val jobs=jobs(due)
            val period=requireNotNull(projection(due,jobs).claimDue(account))
            db.forAccount(account) {
                val current=requireNotNull(jobs.active(account))
                check(current["zone_id"]==east && current["cycle_id"]==cycle && current["period_revision"]==1L)
                check((current["next_due_at"] as java.sql.Timestamp).toInstant()==due)
                val window=requireNotNull(jobs.window(period,start.plusDays(4),ZoneId.of(east),null,null))
                check(window.kind=="NEXT_WEEK" && window.duty.weekStart==start.plusWeeks(1))
            }
        } finally { erase(account) }
        updates.handle(event(4,"timezone"))
        check(sql.queryForList("SELECT account_id FROM subscription_periods WHERE account_id=?",account).isEmpty())
    }

    @Test fun calendarUsesOnlyLatestAttemptForWeek() {
        val account = UUID.randomUUID()
        val plan = UUID.randomUUID()
        val cycle = seed(account,plan)
        try {
            val current = PlanningPeriod(account, UUID.randomUUID(),
                Instant.EPOCH, Instant.parse("2030-01-01T00:00:00Z"),1,ProStatus.ACTIVE)
            val repo = PlanRepository(db,mapper)
            val pending = UUID.randomUUID()
            sql.update("""INSERT INTO generation_jobs(account_id,job_id,cycle_id,week_index,week_start,kind,state,
                grant_id,grant_revision,algorithm_version,seed,error_code,created_at)
                VALUES(?,?,?,0,?,'INITIAL','FAILED',gen_random_uuid(),1,'fixture',1,'DEPENDENCY_UNAVAILABLE',now()-interval '2 hours')""",
                account,UUID.randomUUID(),cycle,start)
            sql.update("""INSERT INTO generation_jobs(account_id,job_id,cycle_id,week_index,week_start,kind,state,
                grant_id,grant_revision,algorithm_version,seed,result_plan_id,result_revision,completed_at,created_at)
                VALUES(?,?,?,0,?,'INITIAL','COMPLETED',gen_random_uuid(),1,'fixture',1,?,1,now(),now()-interval '1 hour')""",
                account,UUID.randomUUID(),cycle,start,plan)
            check(repo.calendar(current,start,start).jobs.singleOrNull()?.jobId==null) { "A failed job survived successful retry" }
            sql.update("""INSERT INTO generation_jobs(account_id,job_id,cycle_id,week_index,week_start,kind,state,
                grant_id,grant_revision,algorithm_version,seed,source_plan_id,source_revision,lease_until)
                VALUES(?,?,?,0,?,'REGENERATE','RUNNING',gen_random_uuid(),1,'fixture',1,?,1,now()+interval '30 seconds')""",
                account,pending,cycle,start,plan)
            check(repo.calendar(current,start,start).jobs.singleOrNull()?.jobId==pending)
        } finally { erase(account) }
    }

    companion object {
        @Container @JvmStatic val pg = PostgreSQLContainer("postgres:18.6-alpine3.24")
    }
}
