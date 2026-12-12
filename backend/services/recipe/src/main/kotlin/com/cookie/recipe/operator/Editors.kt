package com.cookie.recipe.operator

import com.cookie.recipe.*
import com.cookie.recipe.persistence.RecipeDatabase
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.util.UUID

typealias Reply = ResponseEntity<Document>

fun version(match: String?, create: String? = null): Long {
    if (match == null && create == "*") return 0
    if (create != null || match == null || !match.matches(Regex("\"[1-9][0-9]*\"")))
        throw RecipeFailure("EDIT_VERSION_MISMATCH", 412)
    return match.trim('"').toLong()
}

@Component
@OperatorOnly
class Editors(
    private val request: HttpServletRequest, private val auth: Authentication,
    val db: RecipeDatabase, val mapper: ObjectMapper,
) {
    val jdbc get() = db.jdbc
    fun audit(operator: UUID, type: String, id: UUID, before: Long, after: Long?, digest: String) {
        jdbc.update("""INSERT INTO editorial_audit(id,operator_id,action,entity_type,entity_id,request_id,
            change_digest,before_version,after_version) VALUES(?,?,?,?,?,?,?,?,?)""",
            UUID.randomUUID(),operator,request.method+" "+request.requestURI,type,id,
            org.slf4j.MDC.get("requestId")?.let(UUID::fromString) ?: UUID.randomUUID(),digest,before,after)
    }

    // Change visibility only at transaction completion, after mapping, review and audit.
    fun invalidateCatalog() {
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
            object : org.springframework.transaction.support.TransactionSynchronization {
                override fun beforeCommit(readOnly: Boolean) {
                    jdbc.execute("SELECT pg_advisory_xact_lock(91,1)")
                    jdbc.update("UPDATE catalog_state SET revision=revision+1,updated_at=now()")
                }
            })
    }

    fun run(key: UUID? = null, body: Any = "", expected: Long = 0, created: Boolean = false,
            action: (UUID) -> Document): Reply {
        val operator = auth.authenticate(request)
        val operation = request.method + " " + request.requestURI
        val digest = mapper.digest(listOf(operation, expected, body))
        return db.transact {
            auth.recheck(operator)
            jdbc.execute(if (key == null) "SELECT pg_advisory_xact_lock_shared(91,4)" else "SELECT pg_advisory_xact_lock(91,4)")
            val receipt = key?.let { jdbc.queryForList("""SELECT request_hash,result_ref::text FROM operator_commands
                WHERE operator_id=? AND idempotency_key=?""", operator.id, key).singleOrNull() }
            val result = if (receipt != null) {
                if (receipt["request_hash"] != digest) throw RecipeFailure("IDEMPOTENCY_CONFLICT", 409)
                db.metrics.counter("cookie.recipe.commands.replay").increment()
                mapper.document(mapper.readTree(receipt["result_ref"] as String))
            } else action(operator.id).also { result ->
                if (key != null) {
                    jdbc.update("""INSERT INTO operator_commands(operator_id,idempotency_key,operation,request_hash,result_ref)
                        VALUES(?,?,?,?,?::jsonb)""", operator.id, key, operation, digest, mapper.writeValueAsString(result))
                    val field = listOf("recipeId", "ingredientId", "requirementId", "batchId").firstOrNull { it in result }
                    if (field != null) {
                        val after = ((result["editVersion"] ?: result["version"]) as? Number)?.toLong()
                        // The receipt's version belongs to the resource named by the operation.
                        val before = expected
                        audit(operator.id,field.removeSuffix("Id"),UUID.fromString(result.getValue(field).toString()),
                            before,after,digest)
                    }
                }
            }
            val response = ResponseEntity.status(if (created && receipt == null) 201 else 200).cacheControl(CacheControl.noStore())
            (result["editVersion"] ?: result["version"])?.let { response.eTag("\"$it\"") }
            requireNotNull(response.body(result))
        }
    }

    fun page(cursor: String?, load: (limit: Int, offset: Int) -> List<Document>): Document {
        val offset = cursor?.toInt() ?: 0
        require(offset in 0..(Int.MAX_VALUE - 100))
        val items = load(101, offset)
        return buildMap {
            put("items", items.take(100))
            if (items.size > 100) put("nextCursor", (offset + 100).toString())
        }
    }
}
