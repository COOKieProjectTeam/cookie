package com.cookie.recipe

import com.cookie.recipe.client.RecipeRemoteException
import com.cookie.recipe.client.RecipeSnapshotClient
import com.cookie.recipe.client.generated.model.RecipeResolveInput
import com.cookie.recipe.client.generated.model.RecipeSelection
import com.cookie.recipe.domain.*
import com.cookie.recipe.messaging.RecipeDeletion
import com.cookie.recipe.persistence.Publication
import com.cookie.recipe.persistence.ServingTotals
import com.cookie.recipe.persistence.RecipeDatabase
import org.springframework.jdbc.core.JdbcTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Real HTTP, with an owner connection used solely for publication fixtures and lock barriers. */
class RecipeHttpScenarios(
    private val origin: URI, private val http: HttpClient, private val owner: JdbcTemplate,
    private val plans: ScenarioRights, private val clock: ScenarioClock,
    private val db: RecipeDatabase, private val deletion: RecipeDeletion,
    private val event: (UUID) -> ByteArray, private val sign: (UUID) -> String, private val workload: String,
) {
    private val mapper = JsonMapper.builder().findAndAddModules().build()
    private val recipe = owner.queryForObject("SELECT id FROM recipes WHERE editorial_key='published'",UUID::class.java)!!
    private val path = "/v1/recipes/$recipe"
    private val sessions = "/v1/cooking-sessions"
    private val internal = "/internal/v1/recipes/resolve"
    private val start = "$path/cooking-sessions"
    private val quick = "$path/completed-cooking-sessions"
    private val actual = mapOf("actualYield" to Output("6","SERVING"))
    private val change = actual + ("version" to 1)
    private fun account() = UUID.fromString("019a0000-0000-7000-8000-${UUID.randomUUID().toString().takeLast(12)}")
    private fun paid(user: UUID) { plans.grants[user] = clock.instant().plusSeconds(5) }

    private fun call(user: UUID, url: String, status: Int = 200, body: Any? = null,
                     key: UUID = UUID.randomUUID(), method: String = if (body==null) "GET" else "POST"): JsonNode {
        val token = sign(user)
        val request = HttpRequest.newBuilder(origin.resolve(url)).timeout(Duration.ofSeconds(10))
            .header("X-Pro","true").header("Authorization","Bearer "+if (url==internal) workload else token)
        if (url==internal) request.header("X-Cookie-User-Token",token)
        if (body!=null) request.header("Content-Type","application/json").header("Idempotency-Key",key.toString())
            .method(method,HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body)))
        val response = http.send(request.build(),HttpResponse.BodyHandlers.ofString())
        val result = mapper.readTree(response.body())
        if (response.statusCode() >= 400) {
            check(response.headers().allValues("X-Request-Id") == listOf(result.text("requestId")))
            check(!result.has("message") && (!result.has("details") || result.path("details").size() > 0))
        }
        check(response.statusCode()==status) { "$method $url expected $status received ${response.statusCode()} ${result.text("code")}" }
        return result
    }

    private fun snapshot(user: UUID, id: UUID, status: Int=200) =
        call(user,internal,status,mapOf("cookingSessionId" to id))

    private fun locked(card: JsonNode) {
        check(!card.has("variants") && !card.has("composition") && !card.has("equipment"))
        check(!card.path("summary").has("capabilities"))
        check(card.path("purchase").rows("lines").isNotEmpty())
        check(card.path("purchase").rows("lines").all {
            it.has("input") && !it.has("prepared") && !it.has("nutritionPer100") && !it.has("profileId")
        })
        check(card.path("summary").has("nutritionPerServing"))
    }

    fun accessAndHistory() {
        val user = account()
        val other = account()
        val free = call(user,"$path?isPro=true")
        locked(free)
        val original = mapper.treeToValue(free.path("summary").path("selection"),Selection::class.java)
        val input = mapOf("selection" to original,"servings" to 6)
        call(user,"$path/preview",403,input)
        call(user,start,403,input)
        call(user,quick,403,input+actual)
        call(user,internal,403,mapOf("selection" to original))
        call(user,internal,400,emptyMap<String,Any>())
        call(user,internal,400,mapOf("selection" to original,"cookingSessionId" to UUID.randomUUID()))
        paid(user)
        // The provider ran before this command reached the lock. Expiry while queued must still deny it.
        val queued = db.transact {
            db.lock(user)
            val blocked = CompletableFuture.runAsync { call(user,quick,403,input+actual) }
            waiting(user,1)
            clock.advance(5)
            blocked
        }
        queued.get(10,TimeUnit.SECONDS)
        paid(user)
        val full = call(user,path)
        check(full.path("purchase")==free.path("purchase") && full.text("yieldPrompt")=="NONE")
        val pepper = full.path("composition").rows("lines").last().id("lineId")
        val selected = original.copy(excludedLineIds=listOf(pepper))
        val custom = input+("selection" to selected)
        val preview = call(user,"$path/preview",body=custom)
        val source = call(user,internal,body=mapOf("selection" to selected))
        check(source.text("sourceType")=="CATALOG" && source.rows("lines")==preview.rows("lines"))
        check(source.path("nutritionTotal")==preview.path("nutritionTotal"))
        val unavailable=call(user,start,503,input+("plannedCookId" to UUID.randomUUID()))
        check(unavailable.text("code")=="PLANNER_UNAVAILABLE")
        check(unavailable.path("details").text("plannedStartState")=="NOT_STARTED")
        check(call(user,start,400,input+("servings" to 1.5)).text("code")=="INVALID_SERVINGS")
        val key = UUID.randomUUID()
        val active = call(user,start,201,custom,key).id("sessionId")
        val started = call(user,start,200,custom,key)
        check(started.id("sessionId")==active)
        call(user,quick,409,input+actual)
        call(other,"$sessions/$active",404)
        call(other,"$sessions/$active/complete",404,change)
        call(other,"$sessions/$active/cancel",404,mapOf("version" to 1))
        snapshot(other,active,404)
        val client = RecipeSnapshotClient(origin, true)
        val unfinished = org.junit.jupiter.api.assertThrows<RecipeRemoteException> {
            client.resolve(RecipeResolveInput(cookingSessionId = active), workload, sign(user))
        }
        check(unfinished.status == 409 && unfinished.code == "SESSION_NOT_COMPLETED")
        check(unfinished.requestId != null && unfinished.currentVersion == null)
        val stale = RecipeSelection(recipe, original.recipeVersion + 1, original.variantId, emptyList(), emptyList(), emptyList())
        val changed = org.junit.jupiter.api.assertThrows<RecipeRemoteException> {
            client.resolve(RecipeResolveInput(selection = stale), workload, sign(user))
        }
        check(changed.status == 409 && changed.code == "RECIPE_VERSION_CONFLICT")
        check(changed.requestId != null && changed.currentVersion == original.recipeVersion)
        clock.advance(5)
        locked(call(user,path))
        val completed = call(user,"$sessions/$active/complete",body=change)
        check(completed.path("composition")==preview)
        val before = snapshot(user,active)
        val corrected = change + mapOf("version" to 2,"actualYield" to Output("5","SERVING"))
        call(other,"$sessions/$active/yield",404,corrected,method="PATCH")
        call(user,"$sessions/$active/yield",200,corrected,method="PATCH")
        val after = snapshot(user,active)
        check(before.path("basisYield").text("value")=="6" && after.path("basisYield").text("value")=="5")
        fun energy(snapshot: JsonNode, count: Int) = snapshot.path("nutritionTotal").text("calories").toBigDecimal()
            .multiply(count.toBigDecimal()).divide(snapshot.path("basisYield").text("value").toBigDecimal()).intValueExact()
        check(energy(before,1)==300 && energy(after,1)==360)
        check(before.path("lines")==after.path("lines") && before.path("nutritionTotal")==after.path("nutritionTotal"))
        check(call(user,"$sessions/$active").path("composition")==preview)
        check(call(other,"/v1/cooking-history").rows("items").isEmpty())
        call(other,"$path?repeatFromSessionId=$active",404)
        snapshot(other,active,404)
        val repeat = call(user,"$path?repeatFromSessionId=$active")
        locked(repeat)
        check(repeat.text("restriction")=="RECIPE_LOCKED")
        call(user,start,403,custom)
        call(user,quick,403,custom+actual)
        call(user,internal,403,mapOf("selection" to selected))
        paid(user)
        val repeated = call(user,"$path?repeatFromSessionId=$active")
        check(repeated.path("summary").path("selection")==preview.path("selection"))
        check(call(user,start,200,custom,key)==started)
        val cancelledStart = UUID.randomUUID()
        val cancelled = call(user,start,201,input,cancelledStart).id("sessionId")
        val cancelledKey = UUID.randomUUID()
        val cancelledStep = "$sessions/$cancelled/step"
        val move = mapOf("version" to 1,"currentStepIndex" to 1)
        call(user,cancelledStep,200,move,cancelledKey,"PATCH")
        val confirmation = call(user,"$sessions/$cancelled/cancel",body=mapOf("version" to 2))
        check(call(user,start,200,input,cancelledStart)==confirmation)
        val cancelledReplay = call(user,cancelledStep,200,move,cancelledKey,"PATCH")
        check(cancelledReplay==confirmation && !cancelledReplay.has("composition") && cancelledReplay.text("status")=="CANCELLED")
        snapshot(user,cancelled,409)
        check(call(user,internal,body=mapOf("selection" to selected))==source)
        snapshot(other,cancelled,404)
        call(other,"$sessions/$cancelled",404)
        check(!call(user,"$sessions/$cancelled").has("composition"))
        val quickKey = UUID.randomUUID()
        val done = call(user,quick,201,custom+actual,quickKey)
        call(user,quick,409,input+actual,quickKey)
        val id = done.id("sessionId")
        val history = call(user,"/v1/cooking-history?limit=1")
        val cursor = history.text("nextCursor")
        check(history.rows("items").single().id("sessionId")==id && cursor.isNotEmpty())
        call(other,"/v1/cooking-history?limit=1&cursor=$cursor",400)
        val last = call(user,"/v1/cooking-history?limit=1&cursor=$cursor")
        check(last.rows("items").single().id("sessionId")==active)
        snapshot(other,id,404)
        val tablet = account()
        paid(tablet)
        val open = call(tablet,start,201,custom)
        val cooking = open.id("sessionId")
        val step = "$sessions/$cooking/step"
        val forward = mapOf("version" to 1,"currentStepIndex" to 1)
        val stepKey = UUID.randomUUID()
        check(open.path("currentStepIndex").asInt(-1)==0 && open.path("composition").rows("steps").size==2)
        call(other,step,404,forward,method="PATCH")
        call(tablet,step,400,forward+("currentStepIndex" to 2),method="PATCH")
        call(tablet,step,400,forward+("currentStepIndex" to -1),method="PATCH")
        val progress = call(tablet,step,200,forward,stepKey,"PATCH")
        check(progress.path("version").asInt()==2 && progress.path("currentStepIndex").asInt()==1)
        check(call(tablet,step,200,forward,stepKey,"PATCH")==progress)
        call(tablet,step,409,forward+("currentStepIndex" to 0),stepKey,"PATCH")
        check(snapshot(tablet,cooking,409).text("code")=="SESSION_NOT_COMPLETED")
        val independent = call(tablet,internal,body=mapOf("selection" to selected))
        check(independent==source && independent.path("snapshotVersion").asInt()==1)
        owner.update("""UPDATE cooking_sessions SET snapshot=jsonb_set(snapshot,'{yieldPrompt}','"COUNT"')
            WHERE id=?""",cooking)
        check(call(tablet,"$sessions/$cooking")==progress)
        check(call(tablet,step,200,forward,stepKey,"PATCH")==progress)
        publishFixture("STANDARD")
        check(call(tablet,"$sessions/$cooking")==progress)
        check(call(tablet,"/v1/cooking-history").rows("items").single()==progress)
        val back = mapOf("version" to 2,"currentStepIndex" to 0)
        check(call(tablet,step,200,back,method="PATCH").path("currentStepIndex").asInt(-1)==0)
        check(call(tablet,step,200,forward,stepKey,"PATCH")==progress)
        val finished = call(tablet,"$sessions/$cooking/complete",body=mapOf("version" to 3))
        check(!finished.has("actualYield") && finished.text("status")=="COMPLETED")
        check(call(tablet,step,200,forward,stepKey,"PATCH")==progress)
        call(other,step,404,forward,stepKey,"PATCH")
        check(call(tablet,"$sessions/$cooking")==finished)
        val receipts = owner.queryForList("""SELECT result::text FROM recipe_commands
            WHERE account_id=? AND operation=?""",String::class.java,tablet,"step/$cooking")
        check(receipts.size==2)
        for (stored in receipts) {
            val fields = mapper.readTree(stored).propertyNames().toSet()
            check(fields==setOf("sessionId","version","status","currentStepIndex")) { "Step receipt contains $fields" }
        }
        check(snapshot(tablet,cooking).path("basisYield")==open.path("composition").path("basisYield"))
        call(tablet,step,409,back+("version" to 3),method="PATCH")
        call(tablet,step,409,back+("version" to 4),method="PATCH")
        call(tablet,"$sessions/$cooking/yield",400,mapOf("version" to 4),method="PATCH")
        check(call(tablet,"/v1/cooking-history").rows("items").single().path("composition")==open.path("composition"))
        check(call(user,quick,200,custom+actual,quickKey)==done)
        check(call(user,"$path?repeatFromSessionId=$id").path("selectionReset").asBoolean())
        call(user,quick,409,custom+actual)
        val listed = call(user,"/v1/recipes").rows("items").single()
        check(listed.path("selection")==call(user,path).path("summary").path("selection"))
        owner.update("""UPDATE cooking_sessions SET snapshot=jsonb_set(snapshot,'{title}',to_jsonb(repeat('x',524288)))
            WHERE id=?""",id)
        check(snapshot(user,id,500).text("code")=="SNAPSHOT_TOO_LARGE")
        val builder = publishFixture("BUILDER")
        val base = mapOf("servings" to 2,"selection" to builder)
        val edit = base + ("selection" to builder.copy(excludedLineIds=listOf(pepper)))
        val author = call(other,path)
        check(author.has("composition") && !author.has("variants"))
        call(other,"$path/preview",200,base)
        call(other,internal,200,mapOf("selection" to builder))
        call(other,"$path/preview",403,edit)
        call(other,internal,403,mapOf("selection" to edit["selection"]))
        call(other,quick,403,edit+actual)
        call(other,start,403,edit)
        call(other,quick,201,base+actual)
        val demo = publishFixture("STANDARD",true)
        call(other,quick,201,base+actual+("selection" to demo.copy(excludedLineIds=listOf(pepper))))
        check(call(other,path).path("purchase").rows("lines")==free.path("purchase").rows("lines"))
        val mango = java.net.URLEncoder.encode("манго",Charsets.UTF_8)
        check(call(other,"/v1/recipes?q=$mango").rows("items").single().path("selection").id("variantId")==UUID(0,1))
        val pieces = demo.copy(variantId=UUID(0,1))
        val expected = call(other,internal,body=mapOf("selection" to pieces))
        val policy = expected.path("portionPolicy")
        check(expected.path("snapshotVersion").asInt()==2 && policy.text("defaultAmount")=="3")
        val variant = call(other,path).rows("variants").single { it.id("variantId")==pieces.variantId }
        check(variant.path("portionPolicy")==policy && variant.text("yieldPrompt")=="NONE")
        val unmeasured = call(other,quick,201,mapOf("selection" to pieces,"servings" to 27))
        check(unmeasured.path("composition").path("portionPolicy")==policy)
        check(unmeasured.text("status")=="COMPLETED" && unmeasured.text("yieldPrompt")=="NONE" && !unmeasured.has("actualYield"))
        val session = unmeasured.id("sessionId")
        val estimated = snapshot(other,session)
        call(other,"$sessions/$session/yield",400,mapOf("version" to 1,"actualYield" to Output("1.5","PIECE")),method="PATCH")
        call(other,"$sessions/$session/yield",200,mapOf("version" to 1,"actualYield" to Output("24","PIECE")),method="PATCH")
        val measured = snapshot(other,session)
        check(energy(estimated,3)==240 && energy(measured,3)==270 && measured.path("nutritionTotal")==estimated.path("nutritionTotal"))
        val cooked = call(other,quick,201,mapOf("selection" to pieces,"servings" to 27,
            "actualYield" to Output("24","PIECE")))
        val actualPieces = snapshot(other,cooked.id("sessionId"))
        check(energy(expected,3)==240 && energy(actualPieces,3)==270 && energy(actualPieces,2)==180)
        check(measured.path("snapshotVersion").asInt()==2 && measured.path("portionPolicy")==policy)
        val edited = publishFixture("STANDARD",demo=true,pieceDefault="4")
        val current = call(other,internal,body=mapOf("selection" to pieces.copy(recipeVersion=edited.recipeVersion)))
        check(current.path("portionPolicy").text("defaultAmount")=="4")
        check(snapshot(other,session)==measured)
    }

    // Test owner uses the actual projection trigger, including a non-default variant with a lower UUID.
    private fun publishFixture(type: String, demo: Boolean=false, pieceDefault: String="3"): Selection {
        val old = mapper.readValue(owner.queryForObject("""SELECT document::text FROM recipe_versions
            WHERE recipe_id=? AND version_number=2""",String::class.java,recipe),Publication::class.java)
        val version = owner.queryForObject("SELECT current_version+1 FROM recipes WHERE id=?",Long::class.java,recipe)!!
        val metadata = (old.metadata as ObjectNode).put("type",type).put("isDemo",demo)
        val first = old.variants.first()
        val second = first.variant.copy(variantId=UUID(0,1),default=false,output=Output("27","PIECE"),
            serving=Output("1","PIECE"),yieldPrompt="COUNT",label="Манговая",
            portionPolicy=PortionPolicy(1,"PIECE",pieceDefault,
                listOf(PortionMeasure("PIECE","1","0.5")),PlanningRange("2","6","1")))
        val variants = listOf(first.variant,second).map { variant ->
            val resolver = RecipeResolver(variant)
            val selection = Selection(recipe,version,variant.variantId)
            first.copy(variant=variant,original=resolver.resolve(selection),perServing=ServingTotals(resolver.resolve(selection,1).nutritionTotal),normalizedLabel=normalize(variant.label))
        }
        val new = old.copy(version=version,metadata=metadata,variants=variants)
        owner.update("""INSERT INTO recipe_versions(recipe_id,version_number,snapshot_schema_version,document,
            document_hash,default_variant_id,published_by)
            SELECT recipe_id,?,1,?::jsonb,?,default_variant_id,published_by FROM recipe_versions
            WHERE recipe_id=? AND version_number=2""",version,mapper.writeValueAsString(new),mapper.digest(new),recipe)
        owner.update("UPDATE recipes SET current_version=? WHERE id=?",version,recipe)
        owner.update("UPDATE catalog_state SET revision=revision+1")
        return variants.first().original.selection
    }

    fun deletionRaces() {
        val user = account()
        val selection = call(user,path).path("summary").path("selection")
        val input = mapOf("selection" to selection,"servings" to 1)
        val operations = listOf("start","quick","cancel","complete","yield","preference","replay","stepReplay","history","detail","internal")
        java.util.concurrent.Executors.newFixedThreadPool(2).use { pool ->
            for (operation in operations) {
                val subject = account()
                val key = UUID.randomUUID()
                val progress = mapOf("version" to 1,"currentStepIndex" to 1)
                val id = when (operation) {
                    "stepReplay" -> call(subject,start,201,input).id("sessionId").also {
                        call(subject,"$sessions/$it/step",200,progress,key,"PATCH")
                    }
                    "cancel","complete" -> call(subject,start,201,input).id("sessionId")
                    "yield","replay","detail","internal" -> call(subject,quick,201,input+actual,key).id("sessionId")
                    else -> UUID.randomUUID()
                }
                fun denied() {
                    when (operation) {
                        "start" -> call(subject,start,404,input)
                        "quick","replay" -> call(subject,quick,404,input+actual,key)
                        "stepReplay" -> call(subject,"$sessions/$id/step",404,progress,key,"PATCH")
                        "cancel" -> call(subject,"$sessions/$id/cancel",404,mapOf("version" to 1))
                        "complete" -> call(subject,"$sessions/$id/complete",404,change)
                        "yield" -> call(subject,"$sessions/$id/yield",404,change,method="PATCH")
                        "preference" -> call(subject,"$path/preference",404,mapOf("preference" to "FAVORITE"),method="PUT")
                        "history" -> call(subject,"/v1/cooking-history",404)
                        "detail" -> call(subject,"$sessions/$id",404)
                        "internal" -> snapshot(subject,id,404)
                    }
                }
                val both = db.transact {
                    db.lock(subject)
                    val erase = CompletableFuture.runAsync({ deletion.handle(RecipeDeletion.SUBJECT,event(subject)) },pool)
                    waiting(subject,1)
                    val command = CompletableFuture.runAsync({ denied() },pool)
                    waiting(subject,2)
                    listOf(erase,command)
                }
                both.forEach { it.get(10,TimeUnit.SECONDS) }
                check(db.deleted(subject))
                denied()
                for (table in listOf("recipe_account_state","recipe_commands","recipe_preferences",
                    "cooking_sessions","cooking_yield_revisions")) {
                    check(owner.queryForObject("SELECT count(*) FROM $table WHERE account_id=?",Int::class.java,subject)==0)
                }
            }
        }
    }

    private fun waiting(user: UUID, n: Int) {
        org.awaitility.Awaitility.await().pollInterval(Duration.ofMillis(15)).atMost(Duration.ofMillis(1500)).until {
            db.jdbc.queryForObject("""SELECT count(*) FROM pg_locks WHERE locktype='advisory' AND NOT granted
                AND (classid::bigint<<32 | objid::bigint)=hashtextextended(?,0)""",Int::class.java,user.toString())==n
        }
    }
}
