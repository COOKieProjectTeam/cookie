package com.cookie.recipe.persistence

import com.cookie.recipe.*
import com.cookie.recipe.config.RecipeProperties
import com.cookie.recipe.domain.Selection
import com.cookie.meal_planner.client.*
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import com.cookie.user.client.UserPlanningClient
import com.cookie.user.client.generated.model.CookingRestrictions
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.*
import java.util.UUID

internal data class VerifiedBatch(
    val plannedCookId: UUID, val selectionDigest: String, val reviewDigest: String,
    val restrictions: CookingRestrictions,
)

internal data class StartRejection(val code:String,val status:Int,val details:Map<String,String>) {
    fun failure() = RecipeFailure(code,status,details+("plannedStartState" to "ABORTED"))
}

fun interface PlannedCookReader {
    fun read(cook: UUID, user: UUID, workload: String, jwt: String, trace: String?): JsonNode
}

@Component
@ConditionalOnProperty(name=["cookie.recipe.mode"],havingValue="api",matchIfMissing=true)
class PlannerAssignments(settings: RecipeProperties, env: Environment, private val mapper: ObjectMapper): PlannedCookReader {
    private val local=env.activeProfiles.isNotEmpty() && env.activeProfiles.all { it in setOf("test","dev") }
    private val planner=settings.plannerOrigin.takeIf { it.isNotBlank() }?.let { MealPlannerClient(URI.create(it),local) }

    override fun read(cook: UUID, user: UUID, workload: String, jwt: String, trace: String?): JsonNode {
        val client = planner ?: throw PlannerRemoteFailure(503,null)
        return mapper.node(client.getPlannedCookAssignment(cook,user,workload,jwt,trace))
    }

    // Only selected when building against the pre-transition Planner client.
    // The generated read adapter takes precedence as soon as the provider is upgraded.
    @Suppress("UNUSED_PARAMETER","EXTENSION_SHADOWED_BY_MEMBER")
    private fun MealPlannerClient.getPlannedCookAssignment(
        cook: UUID, user: UUID, workload: String, jwt: String, trace: String?,
    ): Any = throw PlannerRemoteFailure(503,null)
}

@Component
@ConditionalOnProperty(name=["cookie.recipe.mode"],havingValue="api",matchIfMissing=true)
class PlannedStarts(
    private val db: RecipeDatabase,private val catalog: Catalog,private val commands: Commands,
    private val reader: PlannedCookReader, private val cooking: Cooking,private val settings: RecipeProperties,private val clock: Clock,env: Environment,
) {
    private val mapper get()=catalog.mapper
    private val local=env.activeProfiles.isNotEmpty() && env.activeProfiles.all { it in setOf("test","dev") }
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

    private fun entitlementExpiry(a:UUID,period:UUID):Instant {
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

    fun start(a: UUID,jwt: String,expires: Instant,key: UUID,cook: UUID,selection: Selection,count: Int,trace: String?): Receipt {
        require(count in 1..9999)
        val operation="planned/"+selection.recipeId
        val hash=mapper.digest(listOf(operation,listOf(selection,count,cook)))

        // Called with the account write lock, both before network I/O and at the final decision.
        fun existing(): Receipt? {
            if (clock.instant()>=expires) throw RecipeFailure("INVALID_ACCESS_TOKEN",401)
            commands.replay(a,key,hash)?.let { return it }
            val session=cooking.linked(a,cook,selection,count) ?: return null
            return commands.save(a,key,operation,hash,session).copy(replay=true)
        }
        db.forAccount(a,true) { listOfNotNull(existing()) }.singleOrNull()?.let { return it }
        if (settings.plannerOrigin.isBlank() || users==null || fixture==null)
            throw RecipeFailure("PLANNER_UNAVAILABLE",503,mapOf("plannedStartState" to "NOT_STARTED"))
        val pro=catalog.rights(a)
        if (!pro()) throw RecipeFailure("PRO_REQUIRED",403)

        val batch: VerifiedBatch
        val until: Instant
        try {
            val assigned=reader.read(cook,a,token(settings.plannerWorkloadPath),jwt,trace)
            if (assigned.id("accountId")!=a || assigned.id("plannedCookId")!=cook ||
                assigned.path("requestedServings").asInt()!=count ||
                mapper.treeToValue(assigned.path("selection"),Selection::class.java)!=selection)
                throw RecipeFailure("PLANNED_SELECTION_MISMATCH",409)
            require(assigned.path("revision").asLong()>0)
            assigned.id("planId")
            val restrictions=users.call(token(settings.userWorkloadPath)) { it.getCookingRestrictions(jwt,trace) }
            if (restrictions.accountId!=a) unavailable()
            until=minOf(expires,Instant.parse(assigned.text("validUntil")),entitlementExpiry(a,assigned.id("periodId")))
            batch=VerifiedBatch(cook,assigned.text("selectionDigest"),assigned.text("reviewDigest"),restrictions)
        } catch (failure:Exception) {
            val error=when (failure) {
                is RecipeFailure -> failure
                is PlannerRemoteFailure -> if(failure.status in listOf(403,404,409))
                    RecipeFailure("PLANNED_COOK_UNAVAILABLE",failure.status) else RecipeFailure("PLANNER_UNAVAILABLE",503)
                else -> RecipeFailure("PLANNER_UNAVAILABLE",503)
            }
            return reject(a,key,operation,hash,error,::existing)
        }
        // The assignment may have been replaced since the read. Pin precisely what was verified.
        return try {
            db.forAccount(a,true) {
                existing()?.let { return@forAccount it }
                commands.ensureAccount(a)
                val session=cooking.startPinned(a,batch,selection,count,pro) { clock.instant()<until }
                commands.save(a,key,operation,hash,session)
            }
        } catch (failure: RecipeFailure) {
            // Database failures and lost commit replies propagate without inferring an outcome.
            if (failure.code in setOf("INVALID_ACCESS_TOKEN","IDEMPOTENCY_CONFLICT","RECONCILIATION_REQUIRED")) throw failure
            reject(a,key,operation,hash,failure,::existing)
        }
    }

    private fun reject(user: UUID,key: UUID,operation: String,hash: String,error: RecipeFailure,
                       existing: () -> Receipt?): Receipt {
        val reason=StartRejection(error.code,error.status,error.details)
        val winner=db.forAccount(user,true) {
            existing()?.let { return@forAccount listOf(it) }
            commands.ensureAccount(user)
            commands.save(user,key,operation,hash,mapOf("plannedRejection" to reason))
            emptyList()
        }
        return winner.singleOrNull() ?: throw reason.failure()
    }
}
