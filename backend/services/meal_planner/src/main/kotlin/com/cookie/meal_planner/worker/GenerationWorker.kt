package com.cookie.meal_planner.worker

import com.cookie.meal_planner.MealPlannerFailure
import com.cookie.meal_planner.application.*
import com.cookie.meal_planner.config.MealPlannerProperties
import com.cookie.meal_planner.domain.*
import com.cookie.meal_planner.integration.*
import com.cookie.meal_planner.messaging.PlannerNotifications
import com.cookie.meal_planner.persistence.*
import jakarta.annotation.PreDestroy
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.*
import java.util.UUID
import java.util.concurrent.*

@Component
class GenerationWorker(
    private val db: MealPlannerDatabase,private val jobs: GenerationJobs,private val publisher: PlanPublisher,
    private val sources: PlanningSources,private val provider: PlanningEntitlementProvider,
    private val settings: MealPlannerProperties,private val clock: Clock,private val notifications: PlannerNotifications,
) {
    private val sql get()=db.jdbc
    private val pool=Executors.newFixedThreadPool(2)
    private val timers=Executors.newScheduledThreadPool(2)
    private val permits=Semaphore(2)

    @PreDestroy
    fun close() { pool.shutdownNow(); timers.shutdownNow() }

    @Scheduled(fixedDelay=500)
    fun poll() {
        if ((!settings.combined && settings.mode!="worker") || settings.fixtureOrigin.isBlank()) return
        if (!permits.tryAcquire()) return
        pool.submit {
            try { claim()?.let(::process) }
            catch (_: Exception) { db.metrics.counter("cookie.meal_planner.worker.failures").increment() }
            finally { permits.release() }
        }
    }

    fun claim(): Job? {
        // Discover candidates without holding a row lock. After the account lock, repeat the predicate
        // inside SKIP LOCKED. A race or deletion simply loses this attempt.
        val entries=sql.queryForList("""SELECT j.account_id,j.job_id,j.state FROM generation_jobs j
            JOIN planning_cycles c USING(account_id,cycle_id)
            JOIN subscription_periods s USING(account_id,period_id)
            WHERE c.status='ACTIVE' AND s.status='ACTIVE'
            AND (s.valid_from,s.valid_from_submicro_ns)<=(statement_timestamp(),0)
            AND (s.valid_until,s.valid_until_submicro_ns)>(statement_timestamp(),0)
            AND ((j.state='PENDING' AND j.next_attempt_at<=clock_timestamp())
                OR (j.state='RUNNING' AND j.lease_until<=clock_timestamp()))
            ORDER BY j.next_attempt_at,j.created_at LIMIT 64""")
        for (row in entries) {
            val a=row["account_id"] as UUID
            val id=row["job_id"] as UUID
            val claimed=db.transact {
                val acquired=sql.queryForObject("SELECT pg_try_advisory_xact_lock(hashtextextended(?,0))",
                    Boolean::class.java,a.toString())==true
                if (!acquired || db.deleted(a)) return@transact emptyList<Job>()
                sql.execute("SELECT pg_advisory_xact_lock_shared(91,3)")
                if (!db.deliverySafe() || db.currentPeriod(a)?.covers(clock.instant()) != true)
                    return@transact emptyList<Job>()
                val affected=sql.update("""UPDATE generation_jobs SET state='RUNNING',phase='CONTEXT',
                    attempt_number=attempt_number+1,fencing_token=fencing_token+1,heartbeat_at=clock_timestamp(),
                    lease_until=clock_timestamp()+interval '30 seconds',retryable=false,error_code=NULL
                    WHERE job_id=(SELECT job_id FROM generation_jobs WHERE account_id=? AND job_id=? AND
                      ((state='PENDING' AND next_attempt_at<=clock_timestamp()) OR
                      (state='RUNNING' AND lease_until<=clock_timestamp())) FOR UPDATE SKIP LOCKED)""",a,id)
                if(affected==1) listOf(jobs.job(a,id)) else emptyList()
            }
            if (claimed.isNotEmpty()) {
                val job=claimed.single()
                if (job.attempt>1 && job.fence>1 && row["state"]=="RUNNING")
                    db.metrics.counter("cookie.meal_planner.jobs.lease.expired").increment()
                return job
            }
        }
        return null
    }

    fun heartbeat(job: Job,phase: String?=null) = db.forAccount(job.account,true) {
        sql.update("""UPDATE generation_jobs SET phase=coalesce(?,phase),heartbeat_at=clock_timestamp(),
            lease_until=clock_timestamp()+interval '30 seconds' WHERE account_id=? AND job_id=? AND state='RUNNING'
            AND fencing_token=? AND lease_until>clock_timestamp()""",phase,job.account,job.id,job.fence)==1
    }

    fun process(job: Job) {
        val budget=AttemptBudget()
        val start=System.nanoTime()
        fun phase(name: String) {
            budget.check()
            if (!heartbeat(job,name)) conflict("STALE_LEASE")
        }
        var until: Instant?=null
        var attemptedRevision = job.revision
        val pulse=timers.scheduleAtFixedRate({ if (System.nanoTime()-start<60_000_000_000L) heartbeat(job) },10,10,TimeUnit.SECONDS)
        try {
            if (job.attempt>3) conflict("DEPENDENCY_UNAVAILABLE")
            val period=jobs.requireCoverage(provider.period(job.account))
            until=period.validUntil
            attemptedRevision=period.revision
            val context=sources.context(period,job.duty)
            if (context.calendar.lastStartedDay>=job.duty.weekStart) conflict("MISSED_WEEK")
            val week=context.week()
            phase("CANDIDATES")
            val candidates=sources.candidates(period,job.duty,week,budget)
            db.metrics.summary("cookie.meal_planner.candidates.accepted").record(candidates.cards.size.toDouble())
            if (candidates.cards.isEmpty() && week.slots.isNotEmpty() && !candidates.truncated)
                conflict(if (candidates.empty) "CATALOG_EMPTY" else "NO_ELIGIBLE_RECIPES")
            phase("SEARCH")
            var verified: VerifiedWeek?=null
            val result=WeeklyGeneration().generate(week,candidates.cards.values.map { it.domain() },job.seed,
                candidates.truncated,SearchBudget()) { menu ->
                phase("RESOLVE")
                verified=sources.exact(period,job.duty,candidates,menu,budget)
                verified?.menu
            }
            db.metrics.summary("cookie.meal_planner.solver.states").record(result.states.toDouble())
            result.pruned.forEach { (reason,count) ->
                db.metrics.counter("cookie.meal_planner.solver.pruned","reason",reason).increment(count.toDouble())
            }
            if (result.error=="SEARCH_BUDGET_EXHAUSTED") db.metrics.counter("cookie.meal_planner.solver.budget.exhausted").increment()
            result.error?.let { conflict(it) }
            phase("VALIDATE")
            val signal=db.forAccount(job.account) {
                jobs.checkCurrent(period)
                db.calendarSignal(job.account)
            }
            val fresh=sources.context(period,job.duty)
            if (context.contextDigest!=fresh.contextDigest || context.planningRevision!=fresh.planningRevision)
                conflict("INPUT_CHANGED")
            val exact=sources.exact(period,job.duty,candidates,result.menus.single(),budget)
            if (exact==null || exact!=verified) conflict("INPUT_CHANGED")
            phase("PUBLISH")
            val valid=sources.publication(period,job.duty)
            budget.check()
            publisher.publish(job,fresh,candidates,exact,period,valid,signal)
            db.metrics.counter("cookie.meal_planner.jobs.completed").increment()
        } catch (e: Exception) {
            val code=(e as? MealPlannerFailure)?.code ?: "DEPENDENCY_UNAVAILABLE"
            fail(job,code,until,attemptedRevision)
        } finally {
            pulse.cancel(false)
            db.metrics.timer("cookie.meal_planner.generation.duration").record(System.nanoTime()-start,TimeUnit.NANOSECONDS)
        }
    }

    private fun fail(job: Job,failure: String,until: Instant?,attemptedRevision: Long) {
        val delay=(1L shl minOf(3,job.attempt))*1000+ThreadLocalRandom.current().nextLong(1000)
        db.forAccount(job.account,true) {
            val current = db.currentPeriod(job.account)
            val code = when {
                current?.covers(clock.instant()) != true -> "ENTITLEMENT_EXPIRED"
                current.revision != attemptedRevision -> "INPUT_CHANGED"
                else -> failure
            }
            val retryable=code in setOf("DEPENDENCY_UNAVAILABLE","INPUT_CHANGED","ENTITLEMENT_UNAVAILABLE","GRANT_DENIED")
            val retry=retryable && job.attempt<3
            val updated=sql.update("""UPDATE generation_jobs SET state=?,lease_until=NULL,error_code=?,retryable=?,
                completed_at=CASE WHEN ? THEN NULL ELSE clock_timestamp() END,
                next_attempt_at=clock_timestamp()+(? * interval '1 millisecond')
                WHERE account_id=? AND job_id=? AND state='RUNNING' AND fencing_token=? AND lease_until>clock_timestamp()""",
                if(retry) "PENDING" else "FAILED",code,retryable,retry,delay,job.account,job.id,job.fence)
            if(updated==0) db.metrics.counter("cookie.meal_planner.jobs.stale.completions").increment()
            else if (!retry) {
                db.metrics.counter("cookie.meal_planner.jobs.failed").increment()
                if (retryable && job.source == null) {
                    // The job exhausted its attempts. Reconsider the automatic week while it is still upcoming.
                    sql.update("""UPDATE subscription_periods SET check_after=least(check_after,?)
                        WHERE account_id=? AND status='ACTIVE'""",
                        java.sql.Timestamp.from(clock.instant().plusSeconds(300)),job.account)
                }
                if(until!=null && code in setOf("NO_ELIGIBLE_RECIPES","TARGETS_NOT_REACHED"))
                    notifications.failed(job.account,job.id,until)
            }
        }
    }
}
