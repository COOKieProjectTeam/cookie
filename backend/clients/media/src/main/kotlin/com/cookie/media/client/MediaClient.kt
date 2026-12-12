package com.cookie.media.client

import com.cookie.media.client.generated.api.MediaInternalApi
import com.cookie.media.client.generated.infrastructure.Serializer
import com.cookie.media.client.generated.model.ResolveMediaRequest
import com.cookie.media.client.generated.model.ResolveMediaResponse
import org.springframework.http.HttpHeaders
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.web.client.RestClient
import java.net.URI
import java.net.http.HttpClient
import java.time.Duration

/** Credentials are scoped to a single call, even when the connection pool is shared. */
class MediaClient(origin: URI, allowLocalHttp: Boolean = false) {
    init {
        val loopback = origin.host in setOf("127.0.0.1", "[::1]", "localhost")
        require(origin.scheme == "https" || (allowLocalHttp && loopback && origin.scheme == "http"))
        require(origin.host != null && origin.path in setOf("", "/") && origin.userInfo == null &&
            origin.query == null && origin.fragment == null)
    }

    @Suppress("DEPRECATION") // The generated Spring 6 transport uses Jackson 2.
    private val http = RestClient.builder().baseUrl(origin.toString().trimEnd('/'))
        .requestFactory(JdkClientHttpRequestFactory(
            HttpClient.newBuilder().connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build(),
        ).apply { setReadTimeout(TIMEOUT) })
        .messageConverters { converters -> converters.add(0, MappingJackson2HttpMessageConverter(Serializer.jacksonObjectMapper)) }
        .build()

    fun resolve(
        request: ResolveMediaRequest,
        workloadToken: String,
        delegatedToken: String,
        traceparent: String?,
    ): ResolveMediaResponse {
        val client = http.mutate().defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer $workloadToken").build()
        return MediaInternalApi(client).resolveMedia(request, delegatedToken, traceparent)
    }

    companion object { private val TIMEOUT = Duration.ofSeconds(2) }
}
