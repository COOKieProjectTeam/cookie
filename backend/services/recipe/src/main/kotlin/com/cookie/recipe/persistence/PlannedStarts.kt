package com.cookie.recipe.persistence

import com.cookie.recipe.*
import com.cookie.recipe.config.RecipeProperties
import com.cookie.recipe.domain.Selection
import com.cookie.meal_planner.client.*
import com.cookie.meal_planner.client.generated.model.*
import com.cookie.user.client.UserPlanningClient
import com.cookie.user.client.generated.model.CookingRestrictions
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.core.env.Environment
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Timestamp
import java.time.*
import java.util.UUID

internal data class VerifiedBatch(val reservation: CookReservation,val restrictions: CookingRestrictions)

private data class StartRejection(val code:String,val status:Int,val details:Map<String,String>) {
    // Also annotate rejections saved before this detail existed, including recovery decisions.
    fun failure() = RecipeFailure(code,status,details+("plannedStartState" to "ABORTED"))
}

@Component
@ConditionalOnProperty(name=["cookie.recipe.mode"],havingValue="api",matchIfMissing=true)
class PlannedStarts(
    private val db: RecipeDatabase,private val catalog: Catalog,private val commands: Commands,
    private val cooking: Cooking,private val settings: RecipeProperties,private val clock: Clock,env: Environment,
) {
    private val sql get()=db.jdbc
    private val mapper get()=catalog.mapper
    private val local=env.activeProfiles.isNotEmpty() && env.activeProfiles.all { it in setOf("test","dev") }
    private val planner=settings.plannerOrigin.takeIf { it.isNotBlank() }?.let { MealPlannerClient(URI.create(it),local) }
    private val users=settings.userOrigin.takeIf { it.isNotBlank() }?.let { UserPlanningClient(URI.create(it),local) }
    private fun unavailable():Nothing=throw RecipeFailure("PLANNER_UNAVAILABLE",503)
    private fun token(path:String)=Files.newInputStream(Path.of(path)).use {
        it.readNBytes(8193).decodeToString().trim().also { raw -> require(raw.length in 1..8192) }
    }
    private val fixture=settings.fixtureOrigin.takeIf { it.isNotBlank() }?.let { value ->
        val origin=URI.create(value)
        require(local && origin.host!=null && origin.userInfo==null && origin.path in setOf("","/") &&
            origin.query==null && origin.fragment==null && (origin.scheme=="https" ||
            (origin.scheme=="http" && origin.host in setOf("localhost","127.0.0.1","[::1]"))))
        origin.resolve("/planned-start")
    }
    private val http=com.cookie.platform.web.BoundedHttpExchange(java.net.http.HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(2)).followRedirects(java.net.http.HttpClient.Redirect.NEVER).build())

    private fun confirm(a:UUID,period:UUID):Instant {
        val body=mapper.writeValueAsBytes(mapOf("accountId" to a,"periodId" to period))
        val timeout=Duration.ofSeconds(3)
        val req=java.net.http.HttpRequest.newBuilder(fixture ?: unavailable()).timeout(timeout)
            .header("Content-Type","application/json").header("Authorization","Bearer "+token(settings.fixtureCredentialPath))
            .POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(body)).build()
        val response=http.send(req,timeout,2048)
        if(response.statusCode()==403) throw RecipeFailure("PRO_REQUIRED",403)
        if(response.statusCode()!=200) unavailable()
        return Instant.parse(mapper.readTree(response.body()).path("validUntil").asString())
    }

    private fun plannerToken()=token(settings.plannerWorkloadPath)

    /** Persist the attempt before reserve. A retry of a committed key never contacts either dependency. */
    fun start(a: UUID,jwt: String,expires: Instant,key: UUID,cook: UUID,selection: Selection,count: Int,trace: String?): Receipt {
        require(count in 1..9999)
        val operation="planned/"+selection.recipeId
        val payload=listOf(selection,count,cook)
        val hash=mapper.digest(listOf(operation,payload))
        fun replay(): Receipt {
            if (clock.instant()>=expires) throw RecipeFailure("INVALID_ACCESS_TOKEN",401)
            return commands.execute(a,key,operation,payload) { throw RecipeFailure("ATTEMPT_CONFLICT",409) }
        }
        // Read decisions before checking dependencies and again under the lock that creates the attempt.
        fun existing(): Receipt? {
            if (clock.instant()>=expires) throw RecipeFailure("INVALID_ACCESS_TOKEN",401)
            if (sql.queryForObject("SELECT EXISTS(SELECT FROM recipe_commands WHERE account_id=? AND idempotency_key=?)",
                    Boolean::class.java,a,key)==true) return replay()
            val old=sql.queryForList("""SELECT request_hash,reason::text FROM planned_start_attempts
                WHERE account_id=? AND idempotency_key=?""",a,key).singleOrNull() ?: return null
            if (old["request_hash"]!=hash) throw RecipeFailure("IDEMPOTENCY_CONFLICT",409)
            val reason=old["reason"] as? String
                ?: throw RecipeFailure("START_PENDING",409,mapOf("plannedStartState" to "PENDING"))
            throw mapper.readValue(reason,StartRejection::class.java).failure()
        }
        db.forAccount(a,true) { listOfNotNull(existing()) }.singleOrNull()?.let { return it }
        if(planner==null || users==null || fixture==null)
            throw RecipeFailure("PLANNER_UNAVAILABLE",503,mapOf("plannedStartState" to "NOT_STARTED"))
        val pro=catalog.rights(a)
        if(!pro()) throw RecipeFailure("PRO_REQUIRED",403)
        val id=UUID.randomUUID()
        val saved=db.forAccount(a,true) {
            existing()?.let { return@forAccount listOf(it) }
            cooking.requireUnusedCook(a,cook)
            sql.update("INSERT INTO recipe_account_state(account_id) VALUES(?) ON CONFLICT DO NOTHING",a)
            sql.update("""INSERT INTO planned_start_attempts(account_id,attempt_id,idempotency_key,request_hash,planned_cook_id)
                VALUES(?,?,?,?,?)""",a,id,key,hash,cook)
            emptyList()
        }
        if (saved.isNotEmpty()) return saved.single()
        val result=try {
            val reserved=planner.call(plannerToken()) {
                it.reservePlannedCook(cook,jwt,CookReservationInput(a,id),trace)
            }
            if (reserved.accountId!=a || reserved.plannedCookId!=cook || reserved.attemptId!=id ||
                reserved.requestedServings!=count || mapper.convertValue(reserved.selection,Selection::class.java)!=selection)
                throw RecipeFailure("PLANNED_SELECTION_MISMATCH",409)
            val restrictions=users.call(token(settings.userWorkloadPath)) {
                it.getCookingRestrictions(jwt,trace)
            }
            if (restrictions.accountId!=a) unavailable()
            val until=minOf(expires,reserved.validUntil.toInstant(),confirm(a,reserved.periodId))
            cooking.startPinned(a,key,VerifiedBatch(reserved,restrictions),selection,count,pro) { clock.instant()<until }
        } catch (failure:Exception) {
            val error=when (failure) {
                is RecipeFailure -> failure
                is PlannerRemoteFailure -> if(failure.status in listOf(403,404,409))
                    RecipeFailure("PLANNED_COOK_UNAVAILABLE",failure.status) else RecipeFailure("PLANNER_UNAVAILABLE",503)
                else -> RecipeFailure("PLANNER_UNAVAILABLE",503)
            }
            // Resolve an ambiguous commit from our own durable state. Never infer ABORTED from a lost reply.
            val outcome=db.forAccount(a,true) {
                val reason=StartRejection(error.code,error.status,error.details)
                sql.update("""UPDATE planned_start_attempts SET state='ABORTED',reason=?::jsonb
                    WHERE account_id=? AND attempt_id=? AND state='PENDING'""",mapper.writeValueAsString(reason),a,id)
                sql.queryForMap("SELECT state,reason::text FROM planned_start_attempts WHERE account_id=? AND attempt_id=?",a,id)
            }
            deliver(a,id,trace)
            if (outcome["state"]=="COMMITTED") return db.forAccount(a,true) { replay() }
            throw mapper.readValue(outcome["reason"] as String,StartRejection::class.java).failure()
        }
        deliver(a,id,trace)
        return result
    }

    /** Recovery makes a decision under the same lock as start. A late start cannot commit once aborted. */
    @Scheduled(fixedDelay=5000)
    fun recover() {
        if(planner==null) return
        val tasks=sql.queryForList("""SELECT account_id,attempt_id FROM planned_start_attempts
            WHERE next_attempt_at<=statement_timestamp()
              AND (state<>'PENDING' OR created_at<statement_timestamp()-interval '45 seconds')
            ORDER BY next_attempt_at LIMIT 32""")
        for (row in tasks) deliver(row["account_id"] as UUID,row["attempt_id"] as UUID)
    }

    private fun deliver(a:UUID,id:UUID,trace:String?=null) {
        try {
            val row=db.forAccount(a,true) {
                sql.update("""UPDATE planned_start_attempts SET state='ABORTED',
                    reason='{"code":"START_INTERRUPTED","status":409,"details":{}}'::jsonb
                    WHERE account_id=? AND attempt_id=? AND state='PENDING'
                    AND created_at<clock_timestamp()-interval '45 seconds'""",a,id)
                sql.update("""UPDATE planned_start_attempts SET next_attempt_at=clock_timestamp()+interval '5 seconds'
                    WHERE account_id=? AND attempt_id=?""",a,id)
                sql.queryForMap("""SELECT t.*,s.version,s.status,s.actual_yield,s.completed_at FROM planned_start_attempts t
                    LEFT JOIN cooking_sessions s ON t.account_id=s.account_id AND t.session_id=s.id
                    WHERE t.account_id=? AND t.attempt_id=?""",a,id)
            }
            if (row["state"]=="PENDING") return
            val remote=planner ?: unavailable()
            val cook=row["planned_cook_id"] as UUID
            val session=row["session_id"] as UUID?
            // Settlement represents IN_PROGRESS v1. Later steps are local even during recovery.
            val version=if (row["status"]=="IN_PROGRESS") 1L else row["version"] as Long? ?: 0L
            if (row["confirmed_at"]==null) {
                val outcome=CookDecision.Outcome.valueOf(row["state"] as String)
                val result=remote.call(plannerToken()) { it.settlePlannedCook(id,CookDecision(a,cook,outcome,session),trace) }
                check(result.state==row["state"])
            }
            if (session!=null && version>1L) {
                val status=SessionFact.Status.valueOf(row["status"] as String)
                val amount=(row["actual_yield"] as java.math.BigDecimal?)?.toPlainString()
                val completed=(row["completed_at"] as Timestamp?)?.toInstant()?.atOffset(ZoneOffset.UTC)
                remote.call(plannerToken()) { it.updatePlannedCookSession(cook,SessionFact(a,session,version,status,amount,completed),trace) }
            }
            db.forAccount(a,true) {
                // A correction may have committed while HTTP was in flight. Never clear that wakeup.
                sql.update("""UPDATE planned_start_attempts a SET confirmed_at=coalesce(confirmed_at,clock_timestamp()),
                    reported_version=greatest(reported_version,?),
                    next_attempt_at=CASE WHEN EXISTS (SELECT FROM cooking_sessions s
                        WHERE s.account_id=a.account_id AND s.id=a.session_id
                          AND s.status<>'IN_PROGRESS' AND s.version>greatest(a.reported_version,?))
                        THEN clock_timestamp() END
                    WHERE account_id=? AND attempt_id=?""",version,version,a,id)
            }
        } catch (_:Exception) {
            db.metrics.counter("cookie.recipe.planned_start.delivery_failures").increment()
        }
    }
}
