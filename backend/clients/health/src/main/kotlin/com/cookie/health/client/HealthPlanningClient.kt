package com.cookie.health.client

import com.cookie.health.client.generated.api.HealthPlanningApi
import com.cookie.health.client.generated.infrastructure.Serializer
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
class HealthPlanningClient(origin: URI, allowLocalHttp: Boolean = false) {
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
                require(response.statusCode.value()==200 || response.statusCode.isError) { "Unexpected Health response status" }
                require(response.headers.contentLength <= MAX_BYTES) { "Health response exceeds 512 KiB" }
                val bytes = response.body.readNBytes(MAX_BYTES + 1)
                require(bytes.size <= MAX_BYTES) { "Health response exceeds 512 KiB" }
                if (response.statusCode.isError) {
                    throw IllegalStateException("Health HTTP ${response.statusCode.value()}")
                }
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


    fun <T> call(workloadToken: String, request: (HealthPlanningApi) -> T): T {
        val call = FutureTask {
            val client = http.mutate().defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer $workloadToken").build()
            request(HealthPlanningApi(client))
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
