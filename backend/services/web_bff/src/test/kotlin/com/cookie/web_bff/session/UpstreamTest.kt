package com.cookie.web_bff.session

import com.cookie.web_bff.generated.browser.model.BrowserActivationStart
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.springframework.mock.env.MockEnvironment
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class UpstreamTest {
    private fun truncated(status: Int, test: (MockEnvironment) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val received = CountDownLatch(1)
        server.createContext("/") { exchange ->
            exchange.use {
                it.requestBody.readAllBytes()
                it.responseHeaders.add("Retry-After", "120")
                it.sendResponseHeaders(status, 100)
                it.responseBody.write(1)
                it.responseBody.flush()
                // Let the client receive the headers before cutting the body.
                // An immediate reset can discard the headers themselves on Windows.
                received.await(2, TimeUnit.SECONDS)
            }
        }
        server.start()
        try {
            test(MockEnvironment().apply {
                setActiveProfiles("test")
                setProperty("web-bff.identity-origin", "http://127.0.0.1:${server.address.port}")
                setProperty("web-bff.user-origin", "http://127.0.0.1:${server.address.port}")
                setProperty("web-bff.issuer", "https://api.cookie.app")
                setProperty("web-bff.audience", "cookie-api")
            })
        } finally {
            received.countDown()
            server.stop(0)
        }
    }

    @Test
    fun truncatedSiteResponsePreservesPauseDuringRefresh() {
        for (code in listOf(429, 503)) truncated(code) { env ->
            val site = SiteIdentity(env, JsonMapper.builder().build())
            val failure = assertThrows<SessionUnavailable> { site.refresh(randomId(), UUID.randomUUID()) }
            assertEquals(120L, failure.retryAfterSeconds)
        }
    }

    @Test
    fun truncatedOwnerResponsePreservesRateLimitAndUnavailablePause(@TempDir dir: Path) {
        val key = ECKeyGenerator(Curve.P_256).keyID(randomId()).generate()
        val path = Files.writeString(dir.resolve("workload.jwk"), key.toJSONString())
        for (code in listOf(429, 503)) truncated(code) { env ->
            env.setProperty("web-bff.workload-key", path.toString())
            env.setProperty("web-bff.workload-issuer", "https://admin.example.invalid")
            val owners = IdentityOwners(env, JsonMapper.builder().findAndAddModules().build())
            fun start() = owners.start(BrowserActivationStart(randomId(), randomId()))
            if (code == 429) {
                val failure = assertThrows<ApiFailure> { start() }
                assertEquals(429, failure.status)
                assertEquals(120L, failure.delay)
            } else assertEquals(120L, assertThrows<SessionUnavailable> { start() }.retryAfterSeconds)
        }
    }
}
