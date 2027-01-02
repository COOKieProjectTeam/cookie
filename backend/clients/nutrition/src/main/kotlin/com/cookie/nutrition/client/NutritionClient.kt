package com.cookie.nutrition.client

import com.cookie.nutrition.client.generated.api.NutritionPlanningApi
import com.cookie.nutrition.client.generated.infrastructure.Serializer
import com.cookie.nutrition.client.generated.model.NutritionPlanningDay
import com.cookie.nutrition.client.generated.model.NutritionPlanningQuery
import com.fasterxml.jackson.databind.DeserializationFeature
import org.springframework.http.HttpHeaders
import org.springframework.http.client.ClientHttpResponse
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.web.client.RestClient
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.http.HttpClient
import java.time.Duration
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** No fallback to a zero day, including on partial or malformed responses. */
class NutritionClient(origin: URI, allowLocalHttp: Boolean = false) {
    init {
        val loopback = origin.host in setOf("127.0.0.1", "::1", "[::1]", "localhost")
        require(origin.scheme == "https" || (allowLocalHttp && loopback && origin.scheme == "http"))
        require(origin.host != null && origin.path in setOf("", "/") && origin.userInfo == null &&
            origin.query == null && origin.fragment == null)
    }

    @Suppress("DEPRECATION")
    private val http = RestClient.builder().baseUrl(origin.toString().trimEnd('/'))
        .requestFactory(JdkClientHttpRequestFactory(
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build(),
        ).apply { setReadTimeout(Duration.ofSeconds(5)) })
        .requestInterceptor { request, body, execution ->
            val response = execution.execute(request, body)
            try {
                check(response.statusCode.value() == 200)
                val bytes = response.body.readNBytes(262145)
                check(bytes.size <= 262144)
                object : ClientHttpResponse by response {
                    override fun getBody() = ByteArrayInputStream(bytes)
                }
            } catch (e: Exception) {
                runCatching { response.body.close() }
                response.close()
                throw e
            }
        }
        .messageConverters { it.add(0, MappingJackson2HttpMessageConverter(Serializer.jacksonObjectMapper.copy()
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT))) }
        .build()

    fun day(accountId: UUID, localDate: LocalDate, planItemIds: List<UUID>, workloadToken: String,
            delegatedToken: String, traceparent: String? = null): NutritionPlanningDay {
        val ids = planItemIds.toList()
        require(ids.size <= 1000 && ids.distinct().size == ids.size)
        val query = NutritionPlanningQuery(accountId, localDate, ids)
        val call = FutureTask {
            val client = http.mutate().defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer $workloadToken").build()
            NutritionPlanningApi(client).readNutritionPlanningDay(delegatedToken, query, traceparent)
        }
        Thread.startVirtualThread(call)
        return try {
            call.get(5, TimeUnit.SECONDS).also { result ->
                check(result.accountId == accountId && result.localDate == localDate && result.revision >= 0)
                check(result.digest.matches(Regex("[a-f0-9]{64}")))
                check(ids.containsAll(result.linkedPlanItemIds) && result.linkedCounts.size == result.linkedPlanItemIds.size)
                check(result.linkedCounts.keys == result.linkedPlanItemIds.map(UUID::toString).toSet())
                check(result.linkedCounts.values.all { it > 0 })
                with(result.total) {
                    val values = listOf(calories, proteinG, fatG, carbsG, fiberG)
                    check(result.complete == values.none { it == null })
                    check(values.filterNotNull().all { it.matches(Regex("[0-9]+([.][0-9]{1,6})?")) })
                }
            }
        } finally {
            call.cancel(true)
        }
    }
}
