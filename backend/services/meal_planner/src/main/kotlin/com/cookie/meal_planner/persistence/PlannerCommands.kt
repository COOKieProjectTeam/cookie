package com.cookie.meal_planner.persistence

import com.cookie.meal_planner.MealPlannerFailure
import tools.jackson.databind.ObjectMapper
import org.springframework.stereotype.Repository
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/** Access, account lock and tombstone are checked by the caller before any receipt lookup. */
@Repository
class PlannerCommands(private val db: MealPlannerDatabase, private val mapper: ObjectMapper) {
    class Command(val account: UUID, val key: UUID, val operation: String, val hash: String)

    fun intent(account: UUID,key: UUID,operation: String,original: Any): Command {
        require(key.version()==4 && key.variant()==2)
        val hash = MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(original))
        return Command(account,key,operation,HexFormat.of().formatHex(hash))
    }

    fun <T: Any> replay(cmd: Command, type: Class<T>): T? {
        val row = db.jdbc.queryForList("""SELECT operation,request_hash,result::text,account_version=state_version AS current_access
            FROM planner_commands JOIN planner_accounts USING(account_id)
            WHERE account_id=? AND idempotency_key=?""",cmd.account,cmd.key).singleOrNull() ?: return null
        if(row["current_access"]!=true) conflict("SUBSCRIPTION_CHANGED")
        if (row["operation"] != cmd.operation || row["request_hash"] != cmd.hash) {
            db.metrics.counter("cookie.meal_planner.commands.conflicts").increment()
            throw MealPlannerFailure("IDEMPOTENCY_CONFLICT",409)
        }
        db.metrics.counter("cookie.meal_planner.commands.replayed").increment()
        return mapper.readValue(row["result"] as String,type)
    }

    fun <T: Any> save(cmd: Command, result: T): T {
        db.jdbc.update("""INSERT INTO planner_commands(account_id,idempotency_key,operation,request_hash,result,account_version)
            VALUES(?,?,?,?,?::jsonb,(SELECT state_version FROM planner_accounts WHERE account_id=?))""",
            cmd.account,cmd.key,cmd.operation,cmd.hash,mapper.writeValueAsString(result),cmd.account)
        return result
    }
}
