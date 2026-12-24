package com.cookie.meal_planner.persistence

import com.cookie.meal_planner.MealPlannerFailure
import com.cookie.meal_planner.application.*
import com.cookie.meal_planner.domain.PlanningCalendar
import com.cookie.meal_planner.domain.WeeklySolver
import com.cookie.meal_planner.generated.model.*
import com.cookie.meal_planner.messaging.PlannerNotifications
import org.springframework.stereotype.Repository
import java.sql.Timestamp
import java.time.*
import java.util.UUID

data class Job(
    val account: UUID, val duty: Duty, val revision: Long, val week: Int, val kind: String, val state: String,
    val fence: Long, val attempt: Int, val source: UUID?, val sourceRevision: Long?, val notify: Boolean,
    val result: UUID?, val resultRevision: Long?, val created: Instant, val completed: Instant?, val phase: String,
    val code: String?, val retryable: Boolean, val seed: Long,
) {
    val id get() = duty.jobId
    fun dto() = MealPlanJob(jobId=id, weekStart=duty.weekStart,weekEnd=duty.weekEnd,kind=kind,
        status=MealPlanJob.Status.valueOf(state),notifyWhenReady=notify,phase=phase,attemptNumber=attempt,retryable=retryable,
        resultPlanId=result,resultRevision=resultRevision,errorCode=code,createdAt=created.atOffset(ZoneOffset.UTC))
}

internal fun readJob(rs: java.sql.ResultSet): Job {
    val start = rs.getObject("week_start",LocalDate::class.java)
    return Job(rs.getObject("account_id",UUID::class.java),Duty(rs.getObject("job_id",UUID::class.java),rs.getObject("grant_id",UUID::class.java),rs.getObject("cycle_id",UUID::class.java),
        start,start.plusDays(6)),rs.getLong("grant_revision"),rs.getInt("week_index"),rs.getString("kind"),
        rs.getString("state"),rs.getLong("fencing_token"),rs.getInt("attempt_number"),
        rs.getObject("source_plan_id",UUID::class.java),rs.getObject("source_revision") as Long?,rs.getBoolean("notify_ready"),
        rs.getObject("result_plan_id",UUID::class.java),rs.getObject("result_revision") as Long?,
        rs.getTimestamp("created_at").toInstant(),rs.getTimestamp("completed_at")?.toInstant(),rs.getString("phase"),
        rs.getString("error_code"),rs.getBoolean("retryable"),rs.getLong("seed"))
}

data class RequestWindow(
    val duty: Duty, val week: Int,val zone: ZoneId,val kind: String, val source: UUID?=null,val expected: Long?=null,
)

fun conflict(code: String): Nothing = throw MealPlannerFailure(code,409)
fun missing(): Nothing = throw MealPlannerFailure("NOT_FOUND",404)

internal fun Map<String,Any?>.periodEnd(): Instant =
    (getValue("valid_until") as Timestamp).toInstant().plusNanos((getValue("valid_until_submicro_ns") as Number).toLong())

@Repository
class GenerationJobs(
    private val db: MealPlannerDatabase,private val notifications: PlannerNotifications,private val clock: Clock,
) {
    private val sql get()=db.jdbc

    fun job(account: UUID,id: UUID): Job = sql.query(
        "SELECT * FROM generation_jobs WHERE account_id=? AND job_id=?", { rs,_ ->
        readJob(rs)
    },account,id).singleOrNull() ?: missing()

    fun active(account: UUID) = sql.queryForList("""SELECT c.*,s.valid_until,s.valid_until_submicro_ns,s.revision AS period_revision FROM planning_cycles c
        JOIN subscription_periods s USING(account_id,period_id) WHERE c.account_id=? AND c.status<>'CLOSED'""",account).singleOrNull()

    /** Called under the account lock, including the final commit after remote checks. */
    fun checkCurrent(period: PlanningPeriod) {
        if (!period.covers(clock.instant())) throw MealPlannerFailure("ENTITLEMENT_EXPIRED",403)
        if (db.currentPeriod(period.accountId) != period) conflict("INPUT_CHANGED")
    }

    fun requireCoverage(period: PlanningPeriod?): PlanningPeriod {
        if (period == null || !period.covers(clock.instant())) conflict("ENTITLEMENT_EXPIRED")
        return period
    }

    fun waitForProfile(period: PlanningPeriod) {
        checkCurrent(period)
        if (active(period.accountId) == null)
            sql.update("""INSERT INTO planning_cycles(account_id,cycle_id,period_id,status)
                VALUES(?,?,?,'WAITING_FOR_INPUT')""",period.accountId,UUID.randomUUID(),period.subscriptionPeriodId)
    }

    fun reschedule(period: PlanningPeriod,zone: ZoneId,today: LocalDate) {
        checkCurrent(period)
        val a=period.accountId
        val current=active(a) ?: return
        // A successful calendar read supersedes the earlier missing-profile response.
        if (current["status"]=="WAITING_FOR_INPUT" && current["anchor_date"]==null) {
            sql.update("UPDATE planning_cycles SET status='CLOSED',version=version+1 WHERE account_id=? AND cycle_id=?",
                a,current["cycle_id"])
            return
        }
        if (current["status"]!="ACTIVE") return
        val cycle=current["cycle_id"] as UUID
        val entries=sql.queryForList("""SELECT p.start_date,j.job_id,j.week_index,j.notify_ready,j.completed_at
            FROM plans p JOIN generation_jobs j ON j.account_id=p.account_id AND p.plan_id=j.result_plan_id
            WHERE p.account_id=? AND p.cycle_id=? AND p.status<>'ARCHIVED' AND p.end_date>=? ORDER BY p.start_date""",a,cycle,today)
        val last=(entries.lastOrNull()?.get("start_date") as? java.sql.Date)?.toLocalDate()
        if (current["zone_id"]!=zone.id) {
            sql.update("UPDATE planning_cycles SET zone_id=?,next_due_at=?,version=version+1 WHERE cycle_id=?",
                zone.id,last?.let { Timestamp.from(PlanningCalendar.next(it,zone)) },cycle)
        }
        for (row in entries) {
            val date=(row["start_date"] as java.sql.Date).toLocalDate()
            if(date<=today) continue
            notifications.published(a,row["job_id"] as UUID,date,zone,row["week_index"]==0,row["notify_ready"] as Boolean,
                period.validUntil,(row["completed_at"] as Timestamp).toInstant())
        }
    }

    fun window(period: PlanningPeriod,today: LocalDate,zone: ZoneId,source: UUID?,expected: Long?,proposal: Duty?=null): RequestWindow? {
        val account=period.accountId
        val current=active(account)?.takeIf { it.periodEnd()>=period.validFrom }
        val cycle=current?.get("cycle_id") as UUID?
        val last=sql.queryForList("""SELECT start_date,week_index,cycle_id FROM plans WHERE account_id=?
            AND cycle_id=? AND status<>'ARCHIVED' ORDER BY start_date DESC LIMIT 1""",account,cycle).singleOrNull()
        val date: LocalDate
        val index: Int
        val kind: String
        val reuse: Boolean
        if (source!=null) {
            val plan = regeneration(account,source,requireNotNull(expected),today)
            if (plan["cycle_id"]!=cycle) conflict("PLAN_CHANGED")
            date=(plan["start_date"] as java.sql.Date).toLocalDate()
            index=plan["week_index"] as Int
            kind="REGENERATE"
            reuse=true
        } else {
            val prior=(last?.get("start_date") as? java.sql.Date)?.toLocalDate()
            val due=PlanningCalendar.due(clock.instant(),zone,period.validFrom,prior,today) ?: return null
            date=due.start
            kind=due.kind
            index=if (due.newCycle) 0 else (last!!["week_index"] as Int)+1
            reuse= !due.newCycle || current?.get("anchor_date")==java.sql.Date.valueOf(date)
        }
        val latest=sql.query("""SELECT * FROM generation_jobs WHERE account_id=? AND week_start=?
            ORDER BY created_at DESC,job_id DESC LIMIT 1""",{ rs,_ -> readJob(rs) },account,date).singleOrNull()
        val running=latest?.takeIf { it.state in setOf("PENDING","RUNNING") }
        if (running!=null && (running.kind!=kind || running.source!=source || running.sourceRevision!=expected))
            conflict("GENERATION_IN_PROGRESS")
        // Keep the proposed identity across preflight and commit. A competing scheduler may have
        // persisted its own job first. Never choose IDs or week dates from a subscription message.
        val cycleId = if (reuse) requireNotNull(cycle) else UUID.randomUUID()
        // While waiting for input, retries of the same window reuse the same grant binding.
        // A terminal attempt changes the namespace for its successor.
        fun identity(field: String) = if (source != null) UUID.randomUUID()
            else UUID.nameUUIDFromBytes("$cycleId/$date/${latest?.id}/$field".toByteArray())
        val duty=running?.duty ?: proposal?.takeIf {
            it.weekStart==date && (if (reuse) it.cycleId==cycle else it.cycleId!=cycle)
        } ?: Duty(identity("job"),identity("grant"),cycleId,date,date.plusDays(6))
        return RequestWindow(duty,index,zone,kind,source,expected)
    }

    fun regeneration(a: UUID,plan: UUID,expected: Long,today: LocalDate): Map<String,Any?> {
        val row=sql.queryForList("SELECT * FROM plans WHERE account_id=? AND plan_id=?",a,plan).singleOrNull() ?: missing()
        if (row["revision"]!=expected) conflict("PLAN_VERSION_CONFLICT")
        if (row["status"]=="ARCHIVED" || (row["start_date"] as java.sql.Date).toLocalDate()<=today)
            conflict("REGENERATION_FORBIDDEN")
        if (sql.queryForObject("""SELECT EXISTS(SELECT FROM cook_start_reservations
            WHERE account_id=? AND plan_id=? AND state='RESERVED')""",Boolean::class.java,a,plan)==true) conflict("COOK_RESERVED")
        if (sql.queryForObject("""SELECT EXISTS(SELECT FROM diary_reservations WHERE account_id=?
            AND plan_id=? AND state='RESERVED')""",Boolean::class.java,a,plan)==true) conflict("DIARY_PROTECTED")
        // A terminal use remains a fact after a cancellation or an unlinked diary entry.
        if (sql.queryForObject("""SELECT EXISTS(
            SELECT FROM cook_start_reservations WHERE account_id=? AND plan_id=? AND state='COMMITTED'
            UNION ALL SELECT FROM diary_reservations WHERE account_id=? AND plan_id=? AND state='COMMITTED'
            UNION ALL SELECT FROM planned_cooks WHERE account_id=? AND plan_id=? AND status IN ('IN_PROGRESS','COMPLETED','CANCELLED')
            UNION ALL SELECT FROM diary_fact_links WHERE account_id=? AND plan_id=?
        )""",Boolean::class.java,a,plan,a,plan,a,plan,a,plan)==true) conflict("REGENERATION_FORBIDDEN")
        return row
    }

    fun expireJobs(account: UUID) {
        sql.update("""UPDATE generation_jobs SET state='FAILED',lease_until=NULL,error_code='ENTITLEMENT_EXPIRED',
            completed_at=clock_timestamp() WHERE account_id=? AND state IN ('PENDING','RUNNING')""",account)
    }

    fun close(account: UUID,gap: Boolean) {
        sql.update("""UPDATE generation_jobs SET state='FAILED',lease_until=NULL,error_code=?,completed_at=clock_timestamp()
            WHERE account_id=? AND state IN ('PENDING','RUNNING')""",if(gap) "ENTITLEMENT_EXPIRED" else "MISSED_WEEK",account)
        sql.update("UPDATE planning_cycles SET status='CLOSED',version=version+1 WHERE account_id=? AND status<>'CLOSED'",account)
        if (gap) {
            sql.update("UPDATE planner_accounts SET state_version=state_version+1 WHERE account_id=?",account)
            notifications.cancel(account)
            sql.queryForList("SELECT plan_id FROM plans WHERE account_id=? AND status<>'ARCHIVED'",UUID::class.java,account)
                .forEach { revise(account,requireNotNull(it),"ARCHIVED","ACCESS_GAP") }
        }
    }

    fun revise(account: UUID,plan: UUID,status: String,reason: String): Long {
        val version=sql.queryForObject("""UPDATE plans SET status=?,revision=revision+1
            WHERE account_id=? AND plan_id=? RETURNING revision""",Long::class.java,status,account,plan)!!
        sql.update("INSERT INTO plan_revisions VALUES(?,?,?,?,?)",account,plan,version,reason,WeeklySolver.VERSION)
        if (status=="ARCHIVED") {
            sql.update("DELETE FROM active_plan_dates WHERE account_id=? AND plan_id=?",account,plan)
            sql.queryForList("""SELECT job_id FROM generation_jobs
                WHERE account_id=? AND result_plan_id=?""",UUID::class.java,account,plan).forEach {
                notifications.cancel(account,it)
            }
        }
        return version
    }

    fun period(period: PlanningPeriod,window: RequestWindow,ready: Boolean) {
        val account=period.accountId
        checkCurrent(period)
        val previous=active(account)
        if (previous!=null && previous["cycle_id"]!=window.duty.cycleId) {
            val gap=previous.periodEnd()<period.validFrom
            if (!gap && window.kind!="RECOVERY" && previous["status"]!="WAITING_FOR_INPUT") conflict("PLAN_CHANGED")
            close(account,gap)
        }
        val changed=sql.update("""INSERT INTO planning_cycles AS c
            (account_id,cycle_id,period_id,anchor_date,zone_id,status,next_due_at)
            VALUES(?,?,?,?,?,?,?) ON CONFLICT(cycle_id) DO UPDATE SET period_id=excluded.period_id,
            status=CASE WHEN c.status='ACTIVE' THEN 'ACTIVE' ELSE excluded.status END,
            zone_id=excluded.zone_id,next_due_at=excluded.next_due_at,version=c.version+1
            WHERE c.account_id=excluded.account_id AND c.status<>'CLOSED' AND c.anchor_date=excluded.anchor_date""",
            account,window.duty.cycleId,period.subscriptionPeriodId,window.duty.weekStart.minusWeeks(window.week.toLong()),
            window.zone.id,if(ready) "ACTIVE" else "WAITING_FOR_INPUT",Timestamp.from(PlanningCalendar.next(window.duty.weekStart,window.zone)))
        if(changed!=1) conflict("PLAN_CHANGED")
        if (ready && window.source==null) db.wakeAt(account,window.duty.weekStart.atStartOfDay(window.zone).toInstant())
    }

    fun enqueue(period: PlanningPeriod,window: RequestWindow): Job {
        val account=period.accountId
        val duty=window.duty
        period(period,window,true)
        sql.update("""INSERT INTO generation_jobs(account_id,job_id,cycle_id,week_index,week_start,kind,grant_id,
            grant_revision,algorithm_version,seed,source_plan_id,source_revision)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING""",account,duty.jobId,duty.cycleId,window.week,
            duty.weekStart,window.kind,duty.grantId,period.revision,WeeklySolver.VERSION,duty.jobId.leastSignificantBits,
            window.source,window.expected)
        val saved=job(account,duty.jobId)
        if(saved.duty!=duty || saved.source!=window.source || saved.sourceRevision!=window.expected ||
            saved.state !in setOf("PENDING","RUNNING")) conflict("PLAN_CHANGED")
        return saved
    }
}
