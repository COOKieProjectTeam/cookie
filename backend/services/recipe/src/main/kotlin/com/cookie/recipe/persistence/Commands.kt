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

    fun execute(user: UUID, key: UUID, operation: String, payload: Any, action: () -> Document): Receipt {
        val hash = mapper.digest(listOf(operation,payload))
        return db.forAccount(user,true) {
            val row = jdbc.queryForList("""SELECT request_hash,result::text FROM recipe_commands
                WHERE account_id=? AND idempotency_key=?""",user,key).singleOrNull()
            if (row!=null) {
                if (row["request_hash"]!=hash) throw RecipeFailure("IDEMPOTENCY_CONFLICT",409)
                db.metrics.counter("cookie.recipe.commands.replay").increment()
                val previous = mapper.document(mapper.readTree(row["result"] as String))
                // A cancelled session no longer grants access to the composition in its start receipt.
                if (previous["status"]=="IN_PROGRESS") {
                    val session = UUID.fromString(previous.getValue("sessionId").toString())
                    val terminal = jdbc.queryForList("""SELECT version FROM cooking_sessions
                        WHERE account_id=? AND id=? AND status='CANCELLED'""",Long::class.java,user,session).singleOrNull()
                    if (terminal!=null) return@forAccount Receipt(mapOf("sessionId" to session,
                        "version" to terminal,"status" to "CANCELLED"),true)
                }
                return@forAccount Receipt(previous,true)
            }
            jdbc.update("INSERT INTO recipe_account_state(account_id) VALUES(?) ON CONFLICT DO NOTHING",user)
            val result = action()
            jdbc.update("INSERT INTO recipe_commands(account_id,idempotency_key,operation,request_hash,result) VALUES(?,?,?,?,?::jsonb)",
                user,key,operation,hash,mapper.writeValueAsString(result))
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
