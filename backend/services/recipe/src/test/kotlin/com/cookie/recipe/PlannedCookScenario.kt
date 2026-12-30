package com.cookie.recipe

import com.cookie.meal_planner.client.PlannerRemoteFailure
import com.cookie.recipe.client.RecipeSnapshotClient
import com.cookie.recipe.client.generated.model.RecipeResolveInput
import com.cookie.recipe.client.generated.model.RecipeCandidate
import com.cookie.recipe.messaging.CookingOutbox
import com.cookie.recipe.persistence.PlannedCookReader
import org.springframework.jdbc.core.JdbcTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Substitute only the provider read. Recipe HTTP, delegation, restrictions and PostgreSQL are real. */
class PlannedCookScenario : PlannedCookReader {
    private val mapper = JsonMapper.builder().findAndAddModules().build()
    private val http = HttpClient.newHttpClient()
    private val reads = AtomicInteger()
    @Volatile private var lookup: (UUID) -> JsonNode = { error("Unexpected read") }

    override fun read(cook: UUID, user: UUID, workload: String, jwt: String, trace: String?): JsonNode {
        reads.incrementAndGet()
        check(workload.isNotBlank() && jwt.isNotBlank() && workload!=jwt)
        return lookup(cook)
    }

    fun checkStart(user: UUID, origin: URI, card: RecipeCandidate, token: String, owner: JdbcTemplate, outbox: CookingOutbox, nutrition: String) {
        owner.update("UPDATE recipe_delivery_guard SET checked_at=clock_timestamp()")
        val plan = UUID.randomUUID()
        val cook = UUID.randomUUID()
        val path = "/v1/recipes/${card.selection.recipeId}/cooking-sessions"
        val body = mapOf("selection" to card.selection,"servings" to 1,"plannedCookId" to cook)
        fun send(p: String, input: Any, key: UUID, expected: Int, duplicate: Boolean=false): JsonNode {
            val request=HttpRequest.newBuilder(origin.resolve(p)).header("Authorization","Bearer $token")
                .header("Content-Type","application/json").header("Idempotency-Key",key.toString()).timeout(Duration.ofSeconds(20))
                .apply { if (duplicate) header("Idempotency-Key",UUID.randomUUID().toString()) }
                .method(if (p.endsWith("/step") || p.endsWith("/yield")) "PATCH" else "POST",
                    HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(input))).build()
            val response=http.send(request,HttpResponse.BodyHandlers.ofString())
            check(response.statusCode()==expected || (expected==0 && response.statusCode() in 200..201)) {
                "Expected $expected, received ${response.statusCode()} ${response.body().take(240)}"
            }
            return mapper.readTree(response.body())
        }
        fun assignment(id: UUID, account: UUID=user) = mapper.node(mapOf(
            "plannedCookId" to id,"planId" to plan,"revision" to 7,"accountId" to account,
            "selection" to card.selection,"selectionDigest" to card.selectionDigest,"reviewDigest" to card.reviewDigest,
            "requestedServings" to 1,"validUntil" to Instant.now().plusSeconds(60).toString(),"periodId" to UUID.randomUUID()))
        fun events() = owner.queryForList("""SELECT envelope::text FROM outbox_events WHERE account_id=?
            ORDER BY version""",String::class.java,user).map { mapper.readTree(it) }

        send(path,body,UUID.randomUUID(),400,duplicate=true)
        lookup = { assignment(it,UUID.randomUUID()) }
        check(send(path,body,UUID.randomUUID(),409).text("code")=="PLANNED_SELECTION_MISMATCH")
        lookup = { throw PlannerRemoteFailure(409,"ASSIGNMENT_CHANGED") }
        check(send(path,body,UUID.randomUUID(),409).text("code")=="PLANNED_COOK_UNAVAILABLE")
        lookup = { throw PlannerRemoteFailure(503,null) }
        val failed = UUID.randomUUID()
        val rejection = send(path,body,failed,503)
        check(rejection.path("details").text("plannedStartState")=="ABORTED")
        lookup = { assignment(it) }
        check(send(path,body,failed,503).path("details")==rejection.path("details"))
        check(send(path,body+("servings" to 2),failed,409).text("code")=="IDEMPOTENCY_CONFLICT")
        check(send(path,body+("servings" to 2),UUID.randomUUID(),409).text("code")=="PLANNED_SELECTION_MISMATCH")
        val ordinary=send(path,body-"plannedCookId",UUID.randomUUID(),201).id("sessionId")
        val blocked=UUID.randomUUID()
        check(send(path,body,blocked,409).path("details").id("sessionId")==ordinary)
        send("/v1/cooking-sessions/$ordinary/cancel",mapOf("version" to 1),UUID.randomUUID(),200)
        check(send(path,body,blocked,409).path("details").text("plannedStartState")=="ABORTED")
        check(events().isEmpty())

        // An outbox failure must roll back both the session and its key.
        val key=UUID.randomUUID()
        owner.execute("ALTER TABLE outbox_events ADD CONSTRAINT test_fail CHECK(false) NOT VALID")
        try {
            val unavailable=send(path,body,key,503)
            check(unavailable.text("code")=="UNAVAILABLE" && !unavailable.has("details"))
        } finally { owner.execute("ALTER TABLE outbox_events DROP CONSTRAINT test_fail") }
        check(owner.queryForObject("SELECT count(*) FROM cooking_sessions WHERE planned_cook_id=?",Int::class.java,cook)==0)

        // Two devices have checked the old assignment before it is replaced.
        val barrier=CyclicBarrier(2) { lookup = { throw PlannerRemoteFailure(409,"ASSIGNMENT_CHANGED") } }
        lookup = { val saved=assignment(it); barrier.await(10,TimeUnit.SECONDS); saved }
        val concurrent=listOf(key,UUID.randomUUID()).map { k ->
            CompletableFuture.supplyAsync { send(path,body,k,0) }
        }.map { it.get(15,TimeUnit.SECONDS) }
        val start=concurrent.first()
        check(start==concurrent.last())
        val id=start.id("sessionId")
        val readCount=reads.get()
        val session="/v1/cooking-sessions/$id"
        val move=mapOf("version" to 1,"currentStepIndex" to 1)
        val stepKey=UUID.randomUUID()
        val step=send("$session/step",move,stepKey,200)
        check(step.path("version").longValue()==2L && send("$session/step",move,stepKey,200)==step)
        check(send(path,body,key,200)==start)
        check(send(path,body,UUID.randomUUID(),200)==step)
        check(events().single().path("payload").text("status")=="IN_PROGRESS")
        val done=send("$session/complete",mapOf("version" to 2),UUID.randomUUID(),200)
        check(!done.has("actualYield"))
        val snapshot=RecipeSnapshotClient(origin,true).resolve(RecipeResolveInput(cookingSessionId=id),nutrition,token)
        check(snapshot.plannedCookId==cook && snapshot.cookingSessionVersion==3L && snapshot.portionPolicy==card.portionPolicy)
        val correction=mapOf("version" to 3,"actualYield" to mapOf("value" to "2","unit" to "SERVING"))
        val correctionKey=UUID.randomUUID()
        repeat(2) { send("$session/yield",correction,correctionKey,200) }
        check(reads.get()==readCount)
        val facts=events()
        check(facts.map { it.path("aggregate_version").asLong() }==listOf(1L,3L,4L))
        for (event in facts) {
            val data=event.path("payload")
            check(event.text("producer")=="recipe" && event.text("event_type")==CookingOutbox.TYPE)
            check(event.path("event_version").asInt()==1 && event.id("aggregate_id")==id)
            check(event.text("aggregate_type")=="cooking_session" && event.path("aggregate_version")==data.path("version"))
            check(data.id("accountId")==user && data.id("plannedCookId")==cook && data.id("sessionId")==id)
            check(!data.has("currentStepIndex") && !data.has("selection"))
        }
        check(!facts[1].path("payload").has("actualYield"))
        check(facts[2].path("payload").text("actualYield")=="2")
        // The OffsetDateTime HTTP codec may trim trailing fractional zeros from Instant's UTC text.
        val completedAt=Instant.parse(done.text("completedAt"))
        check(completedAt.nano%1000==0)
        for (fact in facts.drop(1)) {
            val recorded=Instant.parse(fact.path("payload").text("completedAt"))
            check(recorded==completedAt) { "Completion time changed from $completedAt to $recorded" }
        }
        val second=body+("plannedCookId" to UUID.randomUUID())
        lookup = { assignment(it) }
        val next=send(path,second,UUID.randomUUID(),201).id("sessionId")
        lookup = { error("Already replaced") }
        send("/v1/cooking-sessions/$next/cancel",mapOf("version" to 1),UUID.randomUUID(),200)
        check(send(path,second,UUID.randomUUID(),200).text("status")=="CANCELLED")
        check(events().single { it.id("aggregate_id")==next && it.path("aggregate_version").asInt()==2 }
            .path("payload").text("status")=="CANCELLED")

        val first=outbox.claim()
        check(first.size==5 && outbox.claim().isEmpty())
        val payloads=first.associate { it.id to checkNotNull(outbox.payload(it)) }
        outbox.release(first.first())
        check(owner.queryForObject("""SELECT last_error='DELIVERY_UNCONFIRMED' AND available_at>occurred_at
            FROM outbox_events WHERE event_id=?""",Boolean::class.java,first.first().id)==true)
        owner.update("UPDATE outbox_events SET claimed_until=now() WHERE claim_id IS NOT NULL")
        owner.update("UPDATE outbox_events SET available_at=now()")
        val retried=outbox.claim()
        check(payloads==retried.associate { it.id to outbox.payload(it) })
        check(first.all { outbox.payload(it)==null })
        check(first.none { outbox.complete(it) })
        check(outbox.claim().isEmpty())
        owner.update("UPDATE outbox_events SET claimed_until=now()")
    }
}
