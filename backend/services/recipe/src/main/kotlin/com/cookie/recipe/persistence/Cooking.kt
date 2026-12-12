package com.cookie.recipe.persistence

import com.cookie.recipe.*
import com.cookie.recipe.domain.*
import com.cookie.recipe.security.Cursors
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import java.time.OffsetDateTime
import java.util.UUID

@Component
@ConditionalOnProperty(name=["cookie.recipe.mode"],havingValue="api",matchIfMissing=true)
class Cooking(
    private val db: RecipeDatabase, private val catalog: Catalog, private val commands: Commands,
    private val cursors: Cursors,
) {
    private val jdbc get() = db.jdbc
    private val mapper get() = catalog.mapper

    fun start(user: UUID, key: UUID, recipe: UUID, selection: Selection, count: Int, actual: Output?): Receipt {
        val pro = catalog.pro(user)
        if (count !in 1..9999) throw RecipeFailure("INVALID_SERVINGS")
        return commands.execute(user,key,"start/$recipe",listOf(selection,count,actual)) {
            val existing = jdbc.queryForList("""SELECT id FROM cooking_sessions WHERE account_id=? AND recipe_id=?
                AND status='IN_PROGRESS'""",UUID::class.java,user,recipe).singleOrNull()
            if (existing!=null) throw RecipeFailure("ACTIVE_SESSION_EXISTS",409,
                mapOf("sessionId" to existing.toString(),"actions" to "RESUME,CANCEL"))
            val card = catalog.current(recipe,selection.recipeVersion)
            val composition = catalog.resolve(card,pro,selection,count)
            val id = UUID.randomUUID()
            val expected = composition.basisYield
            require(actual==null || actual.unit==expected.unit)
            val snapshot = mapOf("title" to card.metadata.text("title"),"composition" to composition)
            jdbc.update("""INSERT INTO cooking_sessions(id,account_id,recipe_id,recipe_version,variant_id,selection,base_servings,
                requested_servings,snapshot,expected_yield,yield_unit,serving_size,status,actual_yield,completed_at)
                VALUES(?,?,?,?,?,?::jsonb,?,?,?::jsonb,?,?,?,?,?,CASE WHEN ? THEN now() END)""",
                id,user,recipe,card.version,selection.variantId,mapper.writeValueAsString(composition.selection),
                composition.baseServings,count,mapper.writeValueAsString(snapshot),expected.value.toBigDecimal(),
                expected.unit,composition.serving.amount(),if (actual==null) "IN_PROGRESS" else "COMPLETED",actual?.amount(),actual!=null)
            changed(user,id,1,actual)
            get(user,id)
        }
    }

    private fun changed(user: UUID, id: UUID, version: Long, actual: Output?) {
        if (actual!=null) jdbc.update("""INSERT INTO cooking_yield_revisions(session_id,account_id,version,actual_yield)
            VALUES(?,?,?,?)""",id,user,version,actual.amount())
        jdbc.update("UPDATE recipe_account_state SET history_revision=history_revision+1 WHERE account_id=?",user)
    }

    fun get(user: UUID, id: UUID, lock: Boolean = false): Document {
        val row = jdbc.queryForList("""SELECT id,status,version,snapshot::text,started_at,completed_at,actual_yield,yield_unit
            FROM cooking_sessions WHERE account_id=? AND id=?""" + if (lock) " FOR UPDATE" else "",user,id)
            .singleOrNull() ?: throw RecipeFailure("NOT_FOUND",404)
        return buildMap {
            put("sessionId",id)
            put("version",row.getValue("version")!!)
            put("status",row.getValue("status")!!)
            if (row["status"]!="CANCELLED") {
                putAll(mapper.document(mapper.readTree(row["snapshot"] as String)))
                put("startedAt",(row["started_at"] as java.sql.Timestamp).toInstant().toString())
                row["completed_at"]?.let { put("completedAt",(it as java.sql.Timestamp).toInstant().toString()) }
                row["actual_yield"]?.let { put("actualYield",Output((it as java.math.BigDecimal).toPlainString(),row["yield_unit"] as String)) }
            }
        }
    }

    fun change(user: UUID, key: UUID, id: UUID, version: Long, operation: String, actual: Output?): Receipt =
        commands.execute(user,key,"$operation/$id",listOf(version,actual)) {
            val session = get(user,id,true)
            if (session["version"]!=version) throw RecipeFailure("VERSION_CONFLICT",409)
            val correction = operation=="yield"
            if (session["status"] != (if (correction) "COMPLETED" else "IN_PROGRESS"))
                throw RecipeFailure("SESSION_STATE_CONFLICT",409)
            if (operation=="cancel") {
                jdbc.update("""UPDATE cooking_sessions SET status='CANCELLED',version=version+1,cancelled_at=now()
                    WHERE account_id=? AND id=?""",user,id)
            } else {
                require(actual!=null && actual.unit==mapper.node(session).path("composition").path("basisYield").text("unit"))
                jdbc.update("""UPDATE cooking_sessions SET status='COMPLETED',version=version+1,actual_yield=?,
                    completed_at=coalesce(completed_at,now()) WHERE account_id=? AND id=?""",actual.amount(),user,id)
            }
            changed(user,id,version+1,actual)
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
        val page = jdbc.query("""SELECT id,started_at FROM cooking_sessions WHERE account_id=? AND status IN ('IN_PROGRESS','COMPLETED')
            AND (?::uuid IS NULL OR recipe_id=?) AND (?::text IS NULL OR status=?)
            AND (?::uuid IS NULL OR (started_at,id)<(?,?)) ORDER BY started_at DESC,id DESC LIMIT ?""",
            { row,_ -> row.getObject(1,UUID::class.java) to row.getObject(2,OffsetDateTime::class.java) },
            user,recipe,recipe,status,status,last,time,last,limit+1)
        return buildMap {
            put("items",page.take(limit).map { get(user,it.first) })
            if (page.size>limit) {
                val (id,started) = page[limit-1]
                put("nextCursor",cursors.issue(scope,revision,started.toString()+","+id))
            }
        }
    }

    fun repeat(user: UUID, recipe: UUID, id: UUID, pro: Boolean): Document {
        val session = get(user,id)
        if (session["status"]!="COMPLETED") throw RecipeFailure("NOT_FOUND",404)
        val old = mapper.convertValue(session["composition"],Composition::class.java)
        if (old.selection.recipeId!=recipe) throw RecipeFailure("NOT_FOUND",404)
        val current = catalog.current(recipe)
        if (current.version!=old.selection.recipeVersion)
            return catalog.details(user,current,pro,null)+("selectionReset" to true)
        return try {
            val allowed = catalog.resolve(current,pro,old.selection,old.requestedServings)
            catalog.details(user,current,pro,old.selection.variantId) + mapOf("selectionReset" to false,"composition" to allowed)
        } catch (e: RecipeFailure) {
            if (e.status!=403) throw e
            catalog.details(user,current,pro,null)+mapOf("selectionReset" to true,"restriction" to e.code)
        }
    }
}
