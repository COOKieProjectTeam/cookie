package com.cookie.recipe.persistence

import com.cookie.recipe.*
import com.cookie.recipe.domain.*
import com.cookie.recipe.security.Cursors
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.time.OffsetDateTime
import java.util.UUID

/** These fields are pinned at start. Never borrow later progress, completion or yield on replay. */
internal fun ObjectMapper.pinnedSession(row: Map<String,Any?>): Document =
    (document(readTree(row["snapshot"] as String)) - "algorithm") +
        ("startedAt" to (row["started_at"] as java.sql.Timestamp).toInstant().toString())

/** Keep the historical yield and calculation basis. A withdrawal suppresses all cooking instructions. */
internal fun Document.safeSession(revoked: Boolean, mapper: ObjectMapper): Document {
    if (!revoked) return this
    val composition = this["composition"] ?: return this + ("recipeRevoked" to true)
    return this + mapOf("recipeRevoked" to true, "composition" to
        (mapper.document(composition) + ("steps" to emptyList<String>())))
}

@Component
@ConditionalOnProperty(name=["cookie.recipe.mode"],havingValue="api",matchIfMissing=true)
class Cooking(
    private val db: RecipeDatabase, private val catalog: Catalog, private val commands: Commands,
    private val cursors: Cursors,
) {
    private val jdbc get() = db.jdbc
    private val mapper get() = catalog.mapper

    private fun requireNoActiveSession(user: UUID, recipe: UUID) {
        val existing = jdbc.queryForList("""SELECT id FROM cooking_sessions WHERE account_id=? AND recipe_id=?
            AND status='IN_PROGRESS'""",UUID::class.java,user,recipe).singleOrNull() ?: return
        throw RecipeFailure("ACTIVE_SESSION_EXISTS",409,mapOf("sessionId" to existing.toString(),"actions" to "RESUME,CANCEL"))
    }

    internal fun requireUnusedCook(user: UUID, cook: UUID) {
        val existing=jdbc.queryForList("SELECT id FROM cooking_sessions WHERE account_id=? AND planned_cook_id=?",
            UUID::class.java,user,cook).singleOrNull() ?: return
        throw RecipeFailure("PLANNED_COOK_USED",409,mapOf("sessionId" to existing.toString()))
    }

    fun start(user: UUID, key: UUID, recipe: UUID, selection: Selection, count: Int, actual: Output?, completed: Boolean = false): Receipt {
        val rights = catalog.rights(user)
        if (count !in 1..9999) throw RecipeFailure("INVALID_SERVINGS")
        require(completed || actual==null)
        val operation = if (completed) "quick" else "start"
        return commands.execute(user,key,"$operation/$recipe",listOf(selection,count,actual)) {
            requireNoActiveSession(user,recipe)
            val card = catalog.current(recipe,selection.recipeVersion)
            val composition = catalog.resolve(card,rights(),selection,count)
            val id = UUID.randomUUID()
            val expected = composition.basisYield
            require(actual==null || actual.unit==expected.unit)
            val variant = card.variants.single { it.variant.variantId==selection.variantId }.variant
            val snapshot = mapOf("algorithm" to card.algorithm,"yieldPrompt" to variant.yieldPrompt,
                "title" to card.metadata.text("title"),"composition" to composition)
            jdbc.update("""INSERT INTO cooking_sessions(id,account_id,recipe_id,recipe_version,variant_id,selection,base_servings,
                requested_servings,snapshot,expected_yield,yield_unit,serving_size,status,actual_yield,completed_at)
                VALUES(?,?,?,?,?,?::jsonb,?,?,?::jsonb,?,?,?,?,?,CASE WHEN ? THEN now() END)""",
                id,user,recipe,card.version,selection.variantId,mapper.writeValueAsString(composition.selection),
                composition.baseServings,count,mapper.writeValueAsString(snapshot),expected.value.toBigDecimal(),
                expected.unit,composition.serving.amount(),if (completed) "COMPLETED" else "IN_PROGRESS",actual?.actualAmount(),completed)
            changed(user,id,1,actual)
            get(user,id)
        }
    }

    internal fun startPinned(user: UUID,key: UUID,batch: VerifiedBatch,selection: Selection,count: Int,
                             pro: ()->Boolean,stillValid: ()->Boolean): Receipt {
        val recipe=selection.recipeId
        val attempt=batch.reservation.attemptId
        val cook=batch.reservation.plannedCookId
        return commands.execute(user,key,"planned/$recipe",listOf(selection,count,cook),attempt) {
            requireUnusedCook(user,cook)
            requireNoActiveSession(user,recipe)
            val card=catalog.resolveForVerifiedPlan(batch,selection)
            if (!pro()) throw RecipeFailure("PRO_REQUIRED",403)
            val composition=catalog.resolve(card,true,selection,count)
            val variant=card.variants.single { it.variant.variantId==selection.variantId }.variant
            val snapshot=mapOf("algorithm" to card.algorithm,"yieldPrompt" to variant.yieldPrompt,
                "title" to card.metadata.text("title"),"composition" to composition,"plannedCookId" to cook)
            val expected=composition.basisYield
            val id=UUID.randomUUID()
            if (!stillValid()) throw RecipeFailure("PLANNING_DENIED",403)
            jdbc.update("""INSERT INTO cooking_sessions(id,account_id,recipe_id,recipe_version,variant_id,selection,
                base_servings,requested_servings,snapshot,expected_yield,yield_unit,serving_size,status,planned_cook_id)
                VALUES(?,?,?,?,?,?::jsonb,?,?,?::jsonb,?,?,?,'IN_PROGRESS',?)""",
                id,user,recipe,card.version,selection.variantId,mapper.writeValueAsString(composition.selection),
                composition.baseServings.toBigDecimal(),count.toBigDecimal(),mapper.writeValueAsString(snapshot),
                expected.value.toBigDecimal(),expected.unit,composition.serving.amount(),cook)
            if (jdbc.update("""UPDATE planned_start_attempts SET state='COMMITTED',session_id=?
                WHERE account_id=? AND attempt_id=? AND state='PENDING'""",id,user,attempt)!=1)
                throw RecipeFailure("ATTEMPT_CONFLICT",409)
            changed(user,id,1,null)
            get(user,id)
        }
    }

    private fun changed(user: UUID, id: UUID, version: Long, actual: Output?) {
        if (actual!=null) jdbc.update("""INSERT INTO cooking_yield_revisions(session_id,account_id,version,actual_yield)
            VALUES(?,?,?,?)""",id,user,version,actual.actualAmount())
        jdbc.update("UPDATE recipe_account_state SET history_revision=history_revision+1 WHERE account_id=?",user)
    }

    private val columns = """id,status,version,snapshot::text,started_at,completed_at,actual_yield,yield_unit,current_step_index,
        EXISTS(SELECT FROM recipe_version_revocations q WHERE q.recipe_id=cooking_sessions.recipe_id
            AND q.version_number=cooking_sessions.recipe_version) AS revoked"""

    private fun row(user: UUID, id: UUID, lock: Boolean) =
        jdbc.queryForList("""SELECT $columns FROM cooking_sessions WHERE account_id=? AND id=?""" +
            if (lock) " FOR UPDATE" else "",user,id).singleOrNull() ?: throw RecipeFailure("NOT_FOUND",404)

    fun get(user: UUID, id: UUID, lock: Boolean = false): Document = session(row(user,id,lock))

    private fun session(row: Map<String,Any?>): Document {
        return buildMap {
            put("sessionId",row.getValue("id")!!)
            put("version",row.getValue("version")!!)
            put("status",row.getValue("status")!!)
            if (row["status"]!="CANCELLED") {
                putAll(mapper.pinnedSession(row).safeSession(row["revoked"] == true, mapper))
                put("currentStepIndex",row.getValue("current_step_index")!!)
                row["completed_at"]?.let { put("completedAt",(it as java.sql.Timestamp).toInstant().toString()) }
                row["actual_yield"]?.let { put("actualYield",Output((it as java.math.BigDecimal).toPlainString(),row["yield_unit"] as String)) }
            }
        }
    }

    fun change(user: UUID, key: UUID, id: UUID, version: Long, operation: String, actual: Output?, stepIndex: Int? = null): Receipt =
        commands.execute(user,key,"$operation/$id",listOf(version,actual,stepIndex)) {
            val session = get(user,id,true)
            if (session["version"]!=version) throw RecipeFailure("VERSION_CONFLICT",409)
            val correction = operation=="yield"
            if (session["status"] != (if (correction) "COMPLETED" else "IN_PROGRESS"))
                throw RecipeFailure("SESSION_STATE_CONFLICT",409)
            if (session["recipeRevoked"] == true && operation == "step") throw RecipeFailure("RECIPE_REVOKED",409)
            if (operation=="step") {
                val steps = mapper.node(session).path("composition").rows("steps")
                require(stepIndex!=null && stepIndex in steps.indices)
                jdbc.update("""UPDATE cooking_sessions SET current_step_index=?,version=version+1
                    WHERE account_id=? AND id=?""",stepIndex,user,id)
            } else if (operation=="cancel") {
                jdbc.update("""UPDATE cooking_sessions SET status='CANCELLED',version=version+1,cancelled_at=now()
                    WHERE account_id=? AND id=?""",user,id)
            } else {
                require(operation=="complete" || (correction && actual!=null))
                require(actual==null || actual.unit==mapper.node(session).path("composition").path("basisYield").text("unit"))
                jdbc.update("""UPDATE cooking_sessions SET status='COMPLETED',version=version+1,actual_yield=?,
                    completed_at=coalesce(completed_at,now()) WHERE account_id=? AND id=?""",actual?.actualAmount(),user,id)
            }
            changed(user,id,version+1,actual)
            if (operation!="step" && session["plannedCookId"]!=null) {
                jdbc.update("""UPDATE planned_start_attempts SET next_attempt_at=clock_timestamp()
                    WHERE account_id=? AND session_id=?""",user,id)
            }
            get(user,id)
        }

    fun history(user: UUID, recipe: UUID?, status: String?, cursor: String?, limit: Int): Document {
        require(limit in 1..100 && (status==null || status in setOf("IN_PROGRESS","COMPLETED")))
        val revision = jdbc.queryForObject("SELECT coalesce((SELECT history_revision FROM recipe_account_state WHERE account_id=?),0)",
            Long::class.java,user).toString()
        val scope = "$user:history:$recipe:$status:$limit"
        val after = cursors.after(cursor,scope,revision)
        val time = after?.substringBefore(',')?.let(OffsetDateTime::parse)
        val last = after?.substringAfter(',')?.let(UUID::fromString)
        val page = jdbc.queryForList("""SELECT $columns FROM cooking_sessions WHERE account_id=? AND status IN ('IN_PROGRESS','COMPLETED')
            AND (?::uuid IS NULL OR recipe_id=?) AND (?::text IS NULL OR status=?)
            AND (?::uuid IS NULL OR (started_at,id)<(?,?)) ORDER BY started_at DESC,id DESC LIMIT ?""",
            user,recipe,recipe,status,status,last,time,last,limit+1)
        return buildMap {
            put("items",page.take(limit).map(::session))
            if (page.size>limit) {
                val lastRow = page[limit-1]
                val id = lastRow.getValue("id")
                val started = (lastRow["started_at"] as java.sql.Timestamp).toInstant()
                put("nextCursor",cursors.issue(scope,revision,started.toString()+","+id))
            }
        }
    }

    fun repeat(user: UUID, recipe: UUID, id: UUID, pro: Boolean): Document {
        val row = row(user,id,false)
        if (row["status"]!="COMPLETED") throw RecipeFailure("NOT_FOUND",404)
        val snapshot = mapper.readTree(row["snapshot"] as String)
        val old = mapper.treeToValue(snapshot.path("composition"),Composition::class.java)
        if (old.selection.recipeId!=recipe) throw RecipeFailure("NOT_FOUND",404)
        val current = catalog.current(recipe)
        if (current.version!=old.selection.recipeVersion || current.algorithm!=snapshot.path("algorithm").asInt())
            return catalog.details(user,current,pro,null)+("selectionReset" to true)
        return try {
            catalog.details(user,current,pro,old.selection.variantId,old) + ("selectionReset" to false)
        } catch (e: RecipeFailure) {
            if (e.status!=403) throw e
            catalog.details(user,current,pro,null)+mapOf("selectionReset" to true,"restriction" to e.code)
        }
    }
}
