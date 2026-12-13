package com.cookie.food_catalog

import com.cookie.food_catalog.configuration.FoodCatalogProperties
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

class FoodCatalogRecoveryE2eTest {
    @Test fun oneGetCannotRetryBelowTheBudget() {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1",0),0)
        val requests = java.util.concurrent.atomic.AtomicInteger()
        server.createContext("/") { exchange ->
            requests.incrementAndGet()
            exchange.close() // Lost response after receiving the request.
        }
        server.start()
        try {
            val env = org.springframework.mock.env.MockEnvironment().apply {
                setActiveProfiles("test")
                setProperty("cookie.catalog.test-port",server.address.port.toString())
            }
            val http = com.cookie.food_catalog.infrastructure.off.OffHttp(
                FoodCatalogProperties(),JsonMapper.builder().build(),SimpleMeterRegistry(),env)
            assertThatThrownBy { com.cookie.food_catalog.infrastructure.off.OffProductClient(http).fetch("1") }
            assertThat(requests.get()).isOne()
        } finally { server.stop(0) }
    }

}
