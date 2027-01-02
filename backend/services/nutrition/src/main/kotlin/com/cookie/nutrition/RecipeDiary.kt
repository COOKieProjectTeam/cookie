package com.cookie.nutrition

import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.util.UUID

/** Preview and confirmation use identical server-side source checks and arithmetic. */
@Service
class RecipeDiary(private val diary: NutritionService, private val providers: DiaryProviders,
                  private val planner: AssignmentReader?) {
    private val s get() = diary.snapshots

    private fun <T : Any> locked(user: UUID, work: () -> T): T = requireNotNull(diary.tx.execute {
        diary.lockActive(user)
        work()
    })

    private fun validateSource(source: JsonNode) {
        val history = setOf("historyDishId", "historyVersion")
        val session = setOf("cookingSessionId", "cookingSessionVersion")
        val plan = setOf("planId", "planRevision", "planItemId", "plannedCookId", "plannedAmount")
        val allowed = when {
            source.has("historyDishId") -> {
                s.uuid(source, "historyDishId")
                s.version(source, "historyVersion")
                history
            }
            source.has("cookingSessionId") -> {
                s.uuid(source, "cookingSessionId")
                s.version(source, "cookingSessionVersion")
                session
            }
            else -> {
                val selection = source.path("selection")
                s.uuid(selection, "recipeId")
                s.uuid(selection, "variantId")
                s.version(selection, "recipeVersion")
                setOf("selection")
            }
        }
        val fields = if (source.has("planItemId") && allowed != history) {
            s.uuid(source,"planId")
            s.version(source,"planRevision")
            s.uuid(source, "planItemId")
            s.uuid(source, "plannedCookId")
            val amount = source.path("plannedAmount")
            s.fields(amount, setOf("unit","value"), setOf("unit","value"))
            if (!s.text(amount, "value").matches(Regex("[0-9]{1,10}([.][0-9]{1,20})?"))) invalid()
            allowed + plan
        } else allowed
        s.fields(source, fields, fields)
    }

    private fun matches(a: JsonNode, b: JsonNode) = diary.hash(a) == diary.hash(b)

    private fun resolve(source: JsonNode, assignment: JsonNode?, token: String, trace: String?): ObjectNode {
        val session = source.has("cookingSessionId")
        if (assignment != null) {
            // The assignment ID changes on replacement. Unrelated edits can advance the week.
            if (s.uuid(source,"planId") != s.uuid(assignment,"planId") ||
                s.version(source,"planRevision") > s.version(assignment,"revision") ||
                s.uuid(source,"plannedCookId") != s.uuid(assignment,"plannedCookId") ||
                source.at("/plannedAmount/unit") != assignment.path("unit") ||
                source.at("/plannedAmount/value").asString().toBigDecimal().compareTo(
                    assignment.path("amount").asString().toBigDecimalOrNull() ?: unavailable()) != 0 ||
                session && assignment.hasNonNull("sessionId") &&
                    s.uuid(source,"cookingSessionId") != s.uuid(assignment,"sessionId")) conflict()
        }
        val snapshot = if (assignment != null && !session) {
            // Read only pinned data. A pre-extension Planner cannot safely substitute today's catalog.
            if (!assignment.hasNonNull("nutritionTotal") || !assignment.hasNonNull("title") ||
                !assignment.hasNonNull("basisYield") || !assignment.hasNonNull("serving")) unavailable()
            (assignment.deepCopy() as ObjectNode).also {
                it.remove(listOf("accountId", "sessionId"))
            }
        } else {
            providers.resolve(source, token, trace).also {
                val expected = if (it.hasNonNull("portionPolicy")) 2 else 1
                if (it.path("snapshotVersion").asInt() != expected) unavailable()
                if (session) {
                    if (it.path("sourceType").asString() != "COOKING_SESSION" ||
                        s.uuid(it,"cookingSessionId") != s.uuid(source,"cookingSessionId") ||
                        it.path("cookingSessionVersion").asLong() != s.version(source, "cookingSessionVersion")) conflict()
                } else if (it.path("sourceType").asString() != "CATALOG" || it.hasNonNull("cookingSessionId")) conflict()
            }
        }
        if (!session) {
            val requested = source.path("selection")
            val selected = snapshot.path("selection")
            // Recipe validates and canonicalizes catalog overrides (including defaults and zero steps).
            // A plan already contains the canonical selection, so require the entire pinned variant.
            if (s.uuid(selected,"recipeId") != s.uuid(requested,"recipeId") ||
                s.uuid(selected,"variantId") != s.uuid(requested,"variantId") ||
                s.version(selected,"recipeVersion") != s.version(requested,"recipeVersion") ||
                assignment != null && !matches(selected,requested)) conflict()
        }
        if (assignment != null) {
            // A linked completed session can precede its asynchronous projection in Planner.
            // Either authority must prove the association, and neither may contradict it.
            if (session) {
                if (snapshot.hasNonNull("plannedCookId")) {
                    if (s.uuid(snapshot,"plannedCookId") != s.uuid(assignment,"plannedCookId")) conflict()
                } else if (!assignment.hasNonNull("sessionId")) conflict()
            }
            if (!matches(snapshot.path("selection"), assignment.path("selection")) ||
                snapshot.path("requestedServings").asInt() != assignment.path("requestedServings").asInt()) conflict()
            val serving = snapshot.at("/serving/value").asString().toBigDecimalOrNull() ?: unavailable()
            val count = assignment.path("servingCount").asString().toBigDecimalOrNull() ?: unavailable()
            if ((serving * count).compareTo(assignment.path("amount").asString().toBigDecimal()) != 0) conflict()
            snapshot.set("plannedAmount", source.path("plannedAmount"))
        }
        return snapshot
    }

    fun execute(user: UUID, token: String, trace: String?, correlation: UUID, input: JsonNode,
                preview: Boolean, validUntil: java.time.Instant): NutritionService.Result {
        val source = input.path("source")
        val required = setOf("source","consumedAmount","clientGeneratedId","localDate","eatenAt","timezone","previewDigest")
        if (preview) s.fields(input, setOf("source","consumedAmount"), setOf("source"))
        else {
            s.fields(input, required, required)
            s.foodZone(input)
        }
        validateSource(source)
        val item = source.get("planItemId")?.let { s.uuid(source, "planItemId") }
        val key = if (preview) null else s.uuid(input, "clientGeneratedId")
        val digest = diary.hash(s.obj("addRecipeToDiary" to input))
        fun replay(): NutritionService.Result? {
            if (key == null) return null
            val meal = diary.replay("meals", user, key, digest) ?: return null
            val fact = meal.path("dishes").singleOrNull { it.has("recipeFact") }?.path("recipeFact") ?: conflict()
            return NutritionService.Result(200, fact)
        }

        // A plan read is a point-in-time check, with no side effect at the provider.
        // Never hold the owner lock over HTTP. Re-check the winner on errors as well.
        diary.tx.execute { diary.lockActive(user); replay() }?.let { return it }
        val access = FoodAccess(diary.calendar,user,token,trace,validUntil)
        val external = try {
            if (!preview) {
                access.load()
                access.checkTime(s,input)
            }
            val assignment = item?.let { (planner ?: unavailable()).read(user,it,token,trace) }
            if (assignment != null && (s.uuid(assignment,"accountId") != user ||
                s.uuid(assignment,"planItemId") != item)) conflict()
            if (source.has("historyDishId")) null else resolve(source,assignment,token,trace)
        } catch (e: NutritionFailure) {
            return locked(user) { replay() ?: throw e }
        }
        // During a repeated date, a profile change can open the next day
        // earlier than predicted while we wait for Planner or Recipe.
        if (external != null && access.awaitingOpening) {
            diary.tx.execute { diary.lockActive(user); replay() }?.let { return it }
            access.load()
        }
        return locked(user) {
            replay()?.let { return@locked it }
            if (java.time.Instant.now() >= validUntil) throw NutritionFailure(401,"UNAUTHORIZED")
            val history = if (external == null) diary.historyDish(user, source) else null
            val basis = external ?: requireNotNull(history).path("recipeSnapshot")
            val portions = RecipePortions(s, basis)
            val amount = input.get("consumedAmount") ?: history?.at("/recipeFact/consumedAmount") ?: portions.defaultAmount()
            val calculated = portions.calculate(amount)
            val check = diary.hash(s.obj("source" to source, "calculation" to calculated,
                "total" to basis.path("nutritionTotal"), "assigned" to basis.get("nutrition")))
            if (preview) NutritionService.Result(200,calculated.put("previewDigest",check))
            else {
                if (check != s.text(input,"previewDigest",64)) conflict()
                access.checkTime(s,input)
                val fact = diary.createRecipe(user,requireNotNull(key),digest,input,basis,calculated,correlation)
                access.finish(diary.jdbc)
                NutritionService.Result(201,fact)
            }
        }
    }
}
