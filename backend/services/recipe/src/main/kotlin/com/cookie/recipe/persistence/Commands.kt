package com.cookie.recipe.persistence

import com.cookie.recipe.*
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.util.UUID

data class Receipt(val result: Document, val replay: Boolean)

@Component
@ConditionalOnProperty(name=["cookie.recipe.mode"],havingValue="api",matchIfMissing=true)
class Commands(private val db: RecipeDatabase, private val mapper: ObjectMapper, private val catalog: Catalog) {
    private val jdbc get() = db.jdbc
    private val progressFields = setOf("sessionId","version","status","currentStepIndex")

    fun execute(user: UUID, key: UUID, operation: String, payload: Any, plannedAttempt: UUID?=null, action: () -> Document): Receipt {
        val hash = mapper.digest(listOf(operation,payload))
        return db.forAccount(user,true) {
            val row = jdbc.queryForList("""SELECT request_hash,result::text FROM recipe_commands
                WHERE account_id=? AND idempotency_key=?""",user,key).singleOrNull()
            if (row!=null) {
                if (row["request_hash"]!=hash) throw RecipeFailure("IDEMPOTENCY_CONFLICT",409)
                db.metrics.counter("cookie.recipe.commands.replay").increment()
                val previous = mapper.document(mapper.readTree(row["result"] as String))
                val revoked = previous["sessionId"]?.let { id ->
                    jdbc.queryForObject("""SELECT EXISTS(SELECT FROM cooking_sessions s
                        JOIN recipe_version_revocations v ON s.recipe_id=v.recipe_id AND s.recipe_version=v.version_number
                        WHERE s.account_id=? AND s.id=?)""",Boolean::class.java,user,UUID.fromString(id.toString()))
                } == true
                if (previous["status"]=="IN_PROGRESS") {
                    val session = UUID.fromString(previous.getValue("sessionId").toString())
                    val pinned = jdbc.queryForList("""SELECT version,status,started_at,snapshot::text
                        FROM cooking_sessions WHERE account_id=? AND id=?""",user,session).singleOrNull()
                        ?: throw RecipeFailure("NOT_FOUND",404)
                    if (pinned["status"]=="CANCELLED") return@forAccount Receipt(mapOf("sessionId" to session,
                        "version" to pinned.getValue("version")!!,"status" to "CANCELLED"),true)
                    return@forAccount Receipt((previous + mapper.pinnedSession(pinned)).safeSession(revoked, mapper),true)
                }
                return@forAccount Receipt(previous.safeSession(revoked, mapper),true)
            }
            val found=jdbc.queryForList("""SELECT attempt_id,state FROM planned_start_attempts
                WHERE account_id=? AND idempotency_key=?""",user,key).singleOrNull()
            if (found!=null && (plannedAttempt!=found["attempt_id"] || found["state"]!="PENDING"))
                throw RecipeFailure("IDEMPOTENCY_CONFLICT",409)
            if (found==null && plannedAttempt!=null) throw RecipeFailure("ATTEMPT_MISSING",409)
            jdbc.update("INSERT INTO recipe_account_state(account_id) VALUES(?) ON CONFLICT DO NOTHING",user)
            val result = action()
            // Start and step share the same immutable session. Record only the original progress.
            val receipt = if (result["status"]=="IN_PROGRESS")
                result.filterKeys { it in progressFields } else result
            jdbc.update("INSERT INTO recipe_commands(account_id,idempotency_key,operation,request_hash,result) VALUES(?,?,?,?,?::jsonb)",
                user,key,operation,hash,mapper.writeValueAsString(receipt))
            Receipt(result,false)
        }
    }

    fun preference(user: UUID, recipe: UUID, key: UUID, value: String) =
        execute(user,key,"preference/$recipe",value) {
            catalog.current(recipe)
            if (value!=catalog.preference(user,recipe)) {
                if (value=="NONE") jdbc.update("DELETE FROM recipe_preferences WHERE account_id=? AND recipe_id=?",user,recipe)
                else jdbc.update("""INSERT INTO recipe_preferences(account_id,recipe_id,preference) VALUES(?,?,?)
                    ON CONFLICT(account_id,recipe_id) DO UPDATE SET preference=excluded.preference,updated_at=now()""",user,recipe,value)
                jdbc.update("UPDATE recipe_account_state SET preference_revision=preference_revision+1 WHERE account_id=?",user)
            }
            mapOf("recipeId" to recipe,"preference" to value)
        }
}
