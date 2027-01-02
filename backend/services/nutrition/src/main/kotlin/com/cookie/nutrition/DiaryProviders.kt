package com.cookie.nutrition

import com.cookie.recipe.client.RecipeRemoteException
import com.cookie.recipe.client.RecipeSnapshotClient
import com.cookie.recipe.client.generated.model.RecipeResolveInput
import com.cookie.recipe.client.generated.model.RecipeSelection
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronizationManager
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

@ConfigurationProperties("cookie.nutrition.diary")
data class DiarySettings(
    val userOrigin: String = "", val userTokenPath: String = "",
    val recipeOrigin: String = "", val recipeTokenPath: String = "",
    val plannerOrigin: String = "", val plannerTokenPath: String = "",
)

/** The generated clients own the wire types. Only the calculation snapshot crosses into storage. */
@Component
class DiaryProviders(private val mapper: ObjectMapper, private val config: DiarySettings, env: Environment) {
    private val local = env.activeProfiles.isNotEmpty() && env.activeProfiles.all { it in setOf("dev","test") }
    private val recipe = config.recipeOrigin.takeIf(String::isNotBlank)?.let {
        require(config.recipeTokenPath.isNotBlank())
        RecipeSnapshotClient(URI.create(it), local)
    }
    internal fun workload(path: String): String {
        check(!TransactionSynchronizationManager.isActualTransactionActive())
        val bytes = Files.newInputStream(Path.of(path)).use { it.readNBytes(16385) }
        require(bytes.size in 1..16384)
        return bytes.toString(Charsets.US_ASCII).trim().also { require(it.isNotBlank() && it.none(Char::isWhitespace)) }
    }

    private fun <T> remote(block: () -> T): T = try {
        block()
    } catch (e: Exception) {
        if (e is InterruptedException) Thread.currentThread().interrupt()
        when ((e as? RecipeRemoteException)?.status) {
            400 -> invalid()
            403, 404 -> missing()
            409 -> conflict()
            else -> unavailable()
        }
    }

    fun resolve(source: JsonNode, token: String, trace: String?): ObjectNode {
        val input = if (source.has("selection")) {
            RecipeResolveInput(selection = mapper.treeToValue(source.path("selection"), RecipeSelection::class.java))
        } else RecipeResolveInput(cookingSessionId = UUID.fromString(source.path("cookingSessionId").asString()))
        return remote {
            mapper.valueToTree(checkNotNull(recipe).resolve(input, workload(config.recipeTokenPath), token, trace))
        }
    }
}

fun interface AssignmentReader {
    fun read(user: UUID, item: UUID, token: String, trace: String?): ObjectNode
}
