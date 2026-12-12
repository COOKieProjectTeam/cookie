package com.cookie.nutrition

import com.cookie.media.client.generated.model.ResolveMediaRequest
import com.cookie.media.client.generated.model.ResolveMediaRequest.Purpose
import com.cookie.media.client.generated.model.ResolvedMedia
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.mock.env.MockEnvironment
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue

class DiaryMediaTest {
    private val mapper = JsonMapper.builder().findAndAddModules().build()
    private val snapshots = Snapshots(mapper)
    private fun withoutConfirmation(resolver: MediaResolver?) = DiaryPhotos(snapshots, resolver) { _, _ ->
        error("Reads and failed attachment checks must not enqueue confirmations")
    }
    private fun photo(id: UUID) = ResolvedMedia(id, "https://images.test/$id", "https://images.test/$id-small")
    private fun failure(status: Int, block: () -> Unit) {
        assertThatThrownBy(block).isInstanceOfSatisfying(NutritionFailure::class.java) {
            assertThat(it.status).isEqualTo(status)
        }
    }

    @Test fun `malformed signed link is omitted before public DTO conversion without losing valid photos`() {
        val bad = UUID.randomUUID()
        val good = UUID.randomUUID()
        val dish = snapshots.obj("mediaIds" to listOf(bad, good))
        val photos = withoutConfirmation(MediaResolver {
            listOf(ResolvedMedia(bad, "https://images.test/invalid link", "https://images.test/thumb"), photo(good))
        })
        photos.execute { NutritionService.Result(200, dish) }
        val result = dish.path("photos").toList().map { mapper.treeToValue(it, com.cookie.nutrition.generated.model.DiaryPhoto::class.java) }
        assertThat(result.map { it.id }).containsExactly(good)
    }

    @Test fun `dish ids reject malformed duplicate and oversized arrays`() {
        val id = UUID.randomUUID().toString()
        listOf(null, "url", listOf(1), listOf("1-2-3-4-5"), listOf(id, id.uppercase()),
            List(6) { UUID.randomUUID() }).forEach {
            failure(400) { snapshots.dishPhotos(snapshots.obj("mediaIds" to it)) }
        }
        assertThat(snapshots.dishPhotos(snapshots.obj("mediaIds" to emptyList<String>()))).isEmpty()
    }

    @Test fun `typed KMP patch can detach without encoding default nulls`() {
        val json = com.cookie.mobile.generated.infrastructure.ApiClient.JSON_DEFAULT
        val serialized = json.encodeToString(com.cookie.mobile.generated.model.SavedDishPatch.serializer(),
            com.cookie.mobile.generated.model.SavedDishPatch(1, clearMedia = true))
        val patch = snapshots.savedPatch(mapper.readTree(serialized))
        assertThat(patch.has("clearMedia")).isFalse()
        assertThat(patch.path("mediaId").isNull).isTrue()
        failure(400) { snapshots.savedPatch(snapshots.obj("clearMedia" to true, "mediaId" to UUID.randomUUID())) }
        failure(400) { snapshots.savedPatch(snapshots.obj("clearMedia" to false)) }
    }

    @Test fun `batch reads deduplicate preserve order and omit missing photos`() {
        val ids = List(101) { UUID.randomUUID() }
        val requests = mutableListOf<ResolveMediaRequest>()
        val photos = withoutConfirmation(MediaResolver { request ->
            requests += request
            request.mediaIds.asReversed().filterNot { it == ids[1] }.map(::photo)
        })
        val dishes = (ids + ids.first()).chunked(5).map { snapshots.obj("mediaIds" to it) }
        val body = snapshots.obj("meals" to listOf(snapshots.obj("dishes" to dishes)))
        photos.execute { NutritionService.Result(200, body) }
        assertThat(requests.map { it.mediaIds.size }).containsExactly(100, 1)
        assertThat(requests.all { !it.attach && it.purpose == Purpose.DISH_PHOTO }).isTrue()
        val first = body.path("meals")[0].path("dishes")[0].path("photos")
        assertThat(first.toList().map { it.path("id").stringValue() }).containsExactlyElementsOf(
            listOf(0, 2, 3, 4).map { ids[it].toString() })
    }

    @Test fun `disabled or failing client denies attachment but leaves diary readable`() {
        val id = UUID.randomUUID()
        val dish = snapshots.obj("mediaIds" to listOf(id))
        for (resolver in listOf(null, MediaResolver { error("Offline") })) {
            val photos = withoutConfirmation(resolver)
            failure(503) { photos.execute { photos.attachDishes(listOf(dish)); error("Unexpected write") } }
            val result = withoutConfirmation(resolver).execute { NutritionService.Result(200, dish) }
            assertThat(result.body!!.path("photos").isEmpty).isTrue()
            assertThat(result.body.path("mediaIds")[0].stringValue()).isEqualTo(id.toString())
        }
        val missing = withoutConfirmation(MediaResolver { emptyList() })
        failure(400) { missing.execute { missing.attachDishes(listOf(dish)); error("Unexpected write") } }
    }

    @Test fun `generated resolver propagates distinct credentials reloads workload and handles unavailable ownership`(
        @TempDir dir: Path,
    ) {
        val id = UUID.randomUUID()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val requests = LinkedBlockingQueue<List<String>>()
        server.createContext("/internal/v1/media/resolve") { exchange ->
            val headers = exchange.requestHeaders
            val body = mapper.readTree(exchange.requestBody)
            requests.add(listOf(exchange.requestMethod, headers.getFirst("Authorization"),
                headers.getFirst("X-Cookie-User-Token"), headers.getFirst("traceparent"),
                body.path("purpose").stringValue(), body.path("mediaIds")[0].stringValue()))
            if (body.path("purpose").asString() == "DISH_PHOTO") {
                val response = mapper.writeValueAsBytes(mapOf("items" to listOf(null, photo(id))))
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, response.size.toLong())
                exchange.responseBody.use { it.write(response) }
            } else if (body.path("attach").booleanValue()) {
                exchange.sendResponseHeaders(404, -1)
                exchange.close()
            } else {
                val response = mapper.writeValueAsBytes(mapOf("items" to listOf(photo(id))))
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, response.size.toLong())
                exchange.responseBody.use { it.write(response) }
            }
        }
        server.start()
        try {
            val token = dir.resolve("projected-jwt")
            val settings = MediaSettings("http://127.0.0.1:${server.address.port}", token.toString())
            assertThatThrownBy { DiaryMedia(settings, MockEnvironment()) }.isInstanceOf(IllegalArgumentException::class.java)
            val client = DiaryMedia(settings, MockEnvironment().apply { setActiveProfiles("test") })
            val resolver = checkNotNull(client.forUser("user", "trace"))
            Files.writeString(token, "first")
            val result = resolver.resolve(ResolveMediaRequest(listOf(id), Purpose.SAVED_DISH_PHOTO, false))
            assertThat(result).containsExactly(photo(id))
            Files.writeString(token, "second")
            val photos = withoutConfirmation(resolver)
            failure(400) { photos.execute { photos.attachSaved(snapshots.obj("mediaId" to id)); error("Unexpected write") } }
            for (credential in listOf("first", "second")) {
                assertThat(requests.remove()).containsExactly("POST", "Bearer $credential", "user", "trace",
                    "SAVED_DISH_PHOTO", id.toString())
            }
            val dish = snapshots.obj("mediaIds" to listOf(id))
            withoutConfirmation(resolver).execute { NutritionService.Result(200, dish) }
            assertThat(dish.path("photos")[0].path("id").asString()).isEqualTo(id.toString())
            val attach = withoutConfirmation(resolver)
            failure(503) { attach.execute { attach.attachDishes(listOf(dish)); error("Unexpected write") } }
        } finally {
            server.stop(0)
        }
    }
}
