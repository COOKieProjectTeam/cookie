package com.cookie.recipe.client

import com.cookie.recipe.client.generated.api.RecipeInternalApi
import com.cookie.recipe.client.generated.infrastructure.Serializer
import com.cookie.recipe.client.generated.model.RecipeError
import com.cookie.recipe.client.generated.model.RecipeSnapshot
import com.fasterxml.jackson.databind.DeserializationFeature
import java.util.UUID
import com.cookie.recipe.client.generated.model.RecipeResolveInput
import org.springframework.http.HttpHeaders
import org.springframework.http.client.ClientHttpResponse
import java.io.ByteArrayInputStream
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.web.client.RestClient
import java.net.URI
import java.net.http.HttpClient
import java.time.Duration

/** No raw upstream body or parser exception crosses the client boundary. */
class RecipeRemoteException internal constructor(
    val status: Int,
    val code: String?,
    val requestId: UUID?,
    val details: Map<String, String>,
) : RuntimeException("Recipe HTTP $status") {
    val currentVersion: Long? = if (status == 409 && code == "RECIPE_VERSION_CONFLICT") {
        details["currentVersion"]?.toLongOrNull()?.takeIf { it > 0 }
    } else null
}

internal fun remoteFailure(response: ClientHttpResponse, bytes: ByteArray): RecipeRemoteException {
    val ids = response.headers["X-Request-Id"]
    val header = ids?.singleOrNull()?.let { value ->
        runCatching { UUID.fromString(value) }.getOrNull()?.takeIf { it.toString().equals(value, ignoreCase = true) }
    }
    val error = try {
        Serializer.jacksonObjectMapper.readerFor(RecipeError::class.java)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .readValue<RecipeError?>(bytes)
    } catch (_: java.io.IOException) {
        null
    }
    val valid = error?.takeIf { ids == null || it.requestId == header }
    return RecipeRemoteException(
        response.statusCode.value(), valid?.code, header ?: valid?.requestId, valid?.details.orEmpty(),
    )
}

/** The caller supplies independently issued workload and delegated user tokens for each invocation. */
class RecipeSnapshotClient(origin: URI, allowLocalHttp: Boolean = false) {
    init {
        val loopback = origin.host in setOf("127.0.0.1", "::1", "[::1]", "localhost")
        require(origin.scheme == "https" || (allowLocalHttp && loopback && origin.scheme == "http"))
        require(origin.host != null && origin.path in setOf("", "/") && origin.userInfo == null && origin.query == null && origin.fragment == null)
    }

    @Suppress("DEPRECATION") // Generated 7.24 models use the Jackson 2 Kotlin module.
    private val http = RestClient.builder().baseUrl(origin.toString())
        .requestFactory(JdkClientHttpRequestFactory(
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build(),
        ).apply { setReadTimeout(TIMEOUT) })
        .requestInterceptor { request, body, execution ->
            val response = execution.execute(request, body)
            try {
                require(response.statusCode.value()==200 || response.statusCode.isError) { "Unexpected Recipe response status" }
                require(response.headers.contentLength <= MAX_BYTES) { "Recipe response exceeds 512 KiB" }
                val bytes = response.body.readNBytes(MAX_BYTES + 1)
                require(bytes.size <= MAX_BYTES) { "Recipe response exceeds 512 KiB" }
                if (response.statusCode.isError) throw remoteFailure(response, bytes)
                object : ClientHttpResponse by response {
                    override fun getBody() = ByteArrayInputStream(bytes)
                }
            } catch (e: Exception) {
                // JdkClientHttpResponse.close drains unread bytes. Cancel the body first.
                runCatching { response.body.close() }
                response.close()
                throw e
            }
        }
        .messageConverters { converters -> converters.add(0, MappingJackson2HttpMessageConverter(Serializer.jacksonObjectMapper)) }
        .build()


    fun resolve(input: RecipeResolveInput, workloadToken: String, delegatedToken: String, traceparent: String? = null): RecipeSnapshot {
        val call = FutureTask {
            val client = http.mutate().defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer $workloadToken").build()
            RecipeInternalApi(client).resolveRecipeForNutrition(delegatedToken, input, traceparent)
        }
        Thread.startVirtualThread(call)
        return try {
            call.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
        } catch (exception: java.util.concurrent.ExecutionException) {
            throw exception.cause ?: exception
        } finally {
            call.cancel(true)
        }
    }

    companion object {
        private val TIMEOUT = Duration.ofSeconds(5)
        private const val MAX_BYTES = 524288
    }
}
