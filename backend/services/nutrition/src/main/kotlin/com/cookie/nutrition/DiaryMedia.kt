package com.cookie.nutrition

import com.cookie.media.client.MediaClient
import com.cookie.media.client.generated.model.ResolveMediaRequest
import com.cookie.media.client.generated.model.ResolveMediaRequest.Purpose
import com.cookie.media.client.generated.model.ResolvedMedia
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.web.client.RestClientResponseException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

@ConfigurationProperties("cookie.nutrition.media")
data class MediaSettings(val origin: String = "", val workloadTokenPath: String = "")

fun interface MediaResolver {
    fun resolve(request: ResolveMediaRequest): List<ResolvedMedia>
}

@Component
class DiaryMedia(private val settings: MediaSettings, environment: Environment) {
    private val client = if (settings.origin.isBlank()) null else {
        require(settings.workloadTokenPath.isNotBlank())
        MediaClient(URI.create(settings.origin), environment.acceptsProfiles(Profiles.of("dev", "test")))
    }

    fun forUser(token: String, traceparent: String?): MediaResolver? {
        val enabled = client ?: return null
        return MediaResolver { request ->
            val bytes = Files.newInputStream(Path.of(settings.workloadTokenPath)).use { it.readNBytes(16385) }
            require(bytes.size in 1..16384)
            val credential = bytes.toString(Charsets.US_ASCII).trim()
            require(credential.isNotBlank() && credential.none { it.isWhitespace() })
            enabled.resolve(request, credential, token, traceparent).items
        }
    }
}

/** One operation only. No link or authorization decision is shared across requests. */
internal class DiaryPhotos(
    private val snapshots: Snapshots,
    private val resolver: MediaResolver?,
    private val enqueueConfirmation: (Purpose, List<UUID>) -> Unit,
) {
    private class NeedsVerification(val purpose: Purpose, val ids: List<UUID>) : RuntimeException(null, null, false, false)

    private val links = mutableMapOf<Pair<Purpose, UUID>, ResolvedMedia>()

    fun execute(transaction: () -> NutritionService.Result): NutritionService.Result {
        val result = try {
            transaction()
        } catch (pending: NeedsVerification) {
            // The first pass has validated the full mutation and released the account lock.
            // Re-read under lock afterwards, including tombstone, idempotency and version.
            load(pending.purpose, pending.ids, true)
            transaction()
        }
        result.body?.let(::enrich)
        return result
    }

    fun attachDishes(dishes: List<JsonNode>) {
        val ids = dishes.flatMap { dish -> dish.path("mediaIds").toList().map { UUID.fromString(it.stringValue()) } }
        attach(Purpose.DISH_PHOTO, ids.distinct())
    }

    fun attachSaved(input: JsonNode) {
        if (input.hasNonNull("mediaId")) attach(Purpose.SAVED_DISH_PHOTO, listOf(snapshots.uuid(input, "mediaId")))
    }

    private fun attach(purpose: Purpose, ids: List<UUID>) {
        if (ids.isEmpty()) return
        if (ids.any { (purpose to it) !in links }) throw NeedsVerification(purpose, ids)
        check(TransactionSynchronizationManager.isActualTransactionActive())
        enqueueConfirmation(purpose, ids)
    }

    private fun load(purpose: Purpose, ids: List<UUID>, attach: Boolean) {
        if (ids.isEmpty()) return
        check(!TransactionSynchronizationManager.isActualTransactionActive())
        for (batch in ids.chunked(100)) {
            val photos = try {
                checkNotNull(resolver).resolve(ResolveMediaRequest(batch, purpose, attach))
            } catch (e: Exception) {
                if (e is InterruptedException) Thread.currentThread().interrupt()
                if (!attach) return
                if (e is RestClientResponseException && e.statusCode.value() == 404) throw NutritionFailure(400, "INVALID_MEDIA")
                throw NutritionFailure(503, "MEDIA_UNAVAILABLE")
            }
            // The internal transport uses strings. Never hand a malformed signed link
            // to public URI conversion after the local transaction has committed.
            val byId = photos.filterNotNull().filter { usable(it.url) && usable(it.thumbnailUrl) }.associateBy { it.id }
            if (attach && byId.size != photos.size) throw NutritionFailure(503, "MEDIA_UNAVAILABLE")
            if (attach && byId.keys != batch.toSet()) throw NutritionFailure(400, "INVALID_MEDIA")
            for (id in batch) byId[id]?.let { links[purpose to id] = it }
        }
    }

    private fun usable(link: String): Boolean = try {
        val uri = URI.create(link)
        uri.host != null && uri.userInfo == null && uri.fragment == null &&
            (uri.scheme == "https" || (uri.scheme == "http" && uri.host in setOf("127.0.0.1", "localhost", "[::1]")))
    } catch (_: IllegalArgumentException) {
        false
    }

    // Only the detached HTTP result is enriched, after the write and outbox have committed.
    private fun enrich(body: JsonNode) {
        val dishes = mutableListOf<ObjectNode>()
        val saved = mutableListOf<ObjectNode>()
        fun collect(node: JsonNode) {
            if (node is ObjectNode) {
                if (node.has("mediaIds")) dishes.add(node)
                if (node.hasNonNull("mediaId")) saved.add(node)
                node.properties().forEach { collect(it.value) }
            } else if (node.isArray) node.forEach(::collect)
        }
        collect(body)
        fun dishIds(node: ObjectNode) = node.path("mediaIds").toList().map { UUID.fromString(it.stringValue()) }
        fun savedId(node: ObjectNode) = snapshots.uuid(node, "mediaId")
        fun photo(id: UUID, purpose: Purpose) = links[purpose to id]?.let {
            snapshots.obj("id" to id, "url" to it.url, "thumbnailUrl" to it.thumbnailUrl)
        }
        load(Purpose.DISH_PHOTO, dishes.flatMap(::dishIds).distinct().filter { (Purpose.DISH_PHOTO to it) !in links }, false)
        load(Purpose.SAVED_DISH_PHOTO, saved.map(::savedId).distinct().filter { (Purpose.SAVED_DISH_PHOTO to it) !in links }, false)
        for (dish in dishes) {
            val photos = dishIds(dish).mapNotNull { photo(it, Purpose.DISH_PHOTO) }
            dish.set("photos", snapshots.mapper.valueToTree(photos))
        }
        for (item in saved) photo(savedId(item), Purpose.SAVED_DISH_PHOTO)?.let { item.set("media", it) }
    }
}
