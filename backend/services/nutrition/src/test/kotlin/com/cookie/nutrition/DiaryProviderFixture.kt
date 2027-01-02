package com.cookie.nutrition

import com.sun.net.httpserver.HttpServer
import org.springframework.test.context.DynamicPropertyRegistry
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** Synthetic provider responses over real generated HTTP clients, including the additive sibling schemas. */
class DiaryProviderFixture : AutoCloseable {
    private val s = Snapshots(ObjectMapper())
    val item = UUID.randomUUID()
    val cook = UUID.randomUUID()
    val session = UUID.randomUUID()
    val selection = s.obj("recipeId" to UUID.randomUUID(), "variantId" to UUID.randomUUID(), "recipeVersion" to 3,
        "choiceSelections" to emptyList<String>(), "quantitySteps" to emptyList<String>(), "excludedLineIds" to emptyList<String>())
    val plan = UUID.randomUUID()
    @Volatile var revision = 6L
    @Volatile var replaceAfterRead = false
    @Volatile var replaced = false
    @Volatile var foreign = false
    val provesBatch = com.cookie.recipe.client.generated.model.RecipeSnapshot::class.java.methods.any { it.name == "getPlannedCookId" }
    @Volatile var projected = true
    @Volatile var wrongBatch = false
    val version2 = com.cookie.recipe.client.generated.model.RecipeSnapshot::class.java.methods.any { it.name == "getPortionPolicy" }
    val calls = CopyOnWriteArrayList<Pair<String, JsonNode>>()
    @Volatile var onRecipeRead: (() -> Unit)? = null
    @Volatile var failRead = false
    @Volatile var calories = "800"
    private val policy = s.mapper.readTree("""{"version":1,"primaryUnit":"PIECE","defaultAmount":"3",
        "measures":[{"unit":"PIECE","unitsPerServing":"2","inputStep":"0.5"}],
        "planning":{"min":"2","max":"6","step":"1"}}""")

    fun source(plan: Boolean, completed: Boolean): ObjectNode = s.obj().also {
        if (completed) it.put("cookingSessionId",session.toString()).put("cookingSessionVersion",7)
        else it.set("selection", selection)
        if (plan) {
            it.put("planId",this.plan.toString()).put("planRevision",6L)
            it.put("planItemId",item.toString()).put("plannedCookId",cook.toString())
            it.set("plannedAmount", s.obj("value" to "4","unit" to "PIECE"))
        }
    }

    private fun snapshot() = s.obj("selection" to selection, "title" to "Syrniki",
        "serving" to s.obj("unit" to "PIECE","value" to "2"),
        "basisYield" to s.obj("unit" to "PIECE","value" to "8"), "requestedServings" to 4,
        "nutritionTotal" to s.obj("calories" to calories,"carbsG" to "80","proteinG" to "24","fatG" to "10","fiberG" to "1"))

    fun assignment(owner: UUID): ObjectNode {
        if (replaced) conflict()
        if (failRead) unavailable()
        return snapshot().apply {
            put("accountId",(if (foreign) UUID.randomUUID() else owner).toString())
            put("planId",plan.toString()).put("revision",revision)
            put("planItemId",item.toString()).put("plannedCookId",cook.toString())
            put("amount","4.00").put("unit","PIECE").put("servingCount","2")
            if (projected) put("sessionId",session.toString())
            set("portionPolicy",policy)
            set("nutrition",s.obj("calories" to "400.001","carbsG" to "40","proteinG" to "12","fatG" to "5","fiberG" to "0.5"))
            if (replaceAfterRead) replaced=true
        }
    }

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1",0),0).apply {
        createContext("/") { exchange ->
            exchange.use {
                val path = it.requestURI.path
                val recipe = path.endsWith("/recipes/resolve")
                val body = if (recipe) s.mapper.readTree(it.requestBody) else s.obj()
                if (recipe) onRecipeRead?.invoke()
                calls.add(path to body)
                val expected = if (recipe) "recipe" else "planner"
                check(it.requestHeaders.getFirst("Authorization") == "Bearer $expected")
                check(it.requestHeaders.getFirst("X-Cookie-User-Token") != null)
                val status = when {
                    failRead -> 503
                    !recipe && replaced -> 409
                    else -> 200
                }
                val reply = when {
                    status != 200 -> s.obj()
                    recipe -> snapshot().apply {
                        val completed = body.hasNonNull("cookingSessionId")
                        put("snapshotVersion",if (version2) 2 else 1)
                        if (version2) set("portionPolicy",policy)
                        put("baseServings",4).put("sourceType",if (completed) "COOKING_SESSION" else "CATALOG")
                        if (completed) put("cookingSessionId",session.toString()).put("cookingSessionVersion",7)
                        if (completed && provesBatch) put("plannedCookId",(if (wrongBatch) UUID.randomUUID() else cook).toString())
                        set("ingredientScale",s.obj("numerator" to 4,"denominator" to 4))
                        for (name in listOf("lines","groups","allergens")) set(name,s.mapper.createArrayNode())
                    }
                    else -> {
                        check(it.requestMethod=="GET" && path=="/internal/v1/plan-items/$item")
                        assignment(UUID.fromString(it.requestURI.query.removePrefix("accountId=")))
                    }
                }
                val bytes = s.mapper.writeValueAsBytes(reply)
                it.responseHeaders.add("Content-Type","application/json")
                it.sendResponseHeaders(status,bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        start()
    }
    fun register(registry: DynamicPropertyRegistry) {
        for (provider in listOf("recipe","planner")) {
            val file = Files.createTempFile("diary-test-", ".txt")
            file.toFile().deleteOnExit()
            Files.writeString(file,provider)
            registry.add("cookie.nutrition.diary.$provider-origin") { "http://127.0.0.1:" + server.address.port }
            registry.add("cookie.nutrition.diary.$provider-token-path") { file.toString() }
        }
    }
    override fun close() = server.stop(0)
}
