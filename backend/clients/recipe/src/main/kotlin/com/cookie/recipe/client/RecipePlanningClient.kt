package com.cookie.recipe.client

import com.cookie.recipe.client.generated.api.RecipePlanningApi
import com.cookie.recipe.client.generated.model.RecipeCandidateQuery
import com.cookie.recipe.client.generated.model.RecipeBatchQuery
import com.cookie.recipe.client.generated.infrastructure.Serializer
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

/** The caller supplies independently issued workload and delegated user tokens for each invocation. */
class RecipePlanningClient(origin: URI, allowLocalHttp: Boolean = false) {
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
            require(body.size <= 262144)
            val limit = if (request.uri.path.endsWith("/candidates")) 524288 else 1048576
            val response = execution.execute(request, body)
            try {
                require(response.statusCode.value()==200 || response.statusCode.isError) { "Unexpected Recipe response status" }
                require(response.headers.contentLength <= limit) { "Recipe response exceeds the operation limit" }
                val bytes = response.body.readNBytes(limit + 1)
                require(bytes.size <= limit) { "Recipe response exceeds the operation limit" }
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


    fun candidates(input: RecipeCandidateQuery, workload: String, token: String, scheduled: Boolean, trace: String? = null) =
        call(workload) { if (scheduled) it.listScheduledRecipeCandidates(token,input,trace)
            else it.listRecipePlanningCandidates(token,input,trace) }

    fun pins(input: com.cookie.recipe.client.generated.model.RecipePinQuery, workload: String, token: String, trace: String? = null) =
        call(workload) { it.checkRecipePlanningPins(token,input,trace) }

    fun resolve(input: RecipeBatchQuery, workload: String, token: String, scheduled: Boolean, trace: String? = null) =
        call(workload) { if (scheduled) it.resolveScheduledRecipeBatch(token,input,trace)
            else it.resolveRecipePlanningBatch(token,input,trace) }

    private fun <T> call(workload: String, operation: (RecipePlanningApi) -> T): T {
        val call = FutureTask {
            val client = http.mutate().defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer $workload").build()
            operation(RecipePlanningApi(client))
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
    }
}
