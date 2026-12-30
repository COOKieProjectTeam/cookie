package com.cookie.nutrition

import com.cookie.nutrition.client.NutritionClient
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.*
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.URI
import java.time.LocalDate
import java.util.UUID

class NutritionPlanningClientTest {
    @Test fun malformedDayCannotMasqueradeAsEmptyOrRoundToCurrentRevision() {
        val user = UUID.randomUUID()
        val item = UUID.randomUUID()
        val valid = """{"accountId":"$user","localDate":"2026-01-02","revision":1,"complete":true,
            "digest":"${"a".repeat(64)}","linkedPlanItemIds":["$item"],"linkedCounts":{"$item":1},
            "total":{"calories":"1","proteinG":"2","carbsG":"3","fatG":"4","fiberG":"5"}}"""
        val response = java.util.concurrent.atomic.AtomicReference(valid)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/") { exchange ->
            exchange.use {
                val bytes = response.get().toByteArray()
                it.responseHeaders.add("Content-Type","application/json")
                it.sendResponseHeaders(200,bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        server.start()
        try {
            val client = NutritionClient(URI("http://127.0.0.1:"+server.address.port),true)
            fun load() = client.day(user,LocalDate.parse("2026-01-02"),listOf(item),"workload","delegated")
            assertThat(load().revision).isOne()
            for (bad in listOf(valid.replace(":1,",":1.5,"),valid.replace(":1,",":null,"),valid.replace(":1}",":1.5}"))) {
                response.set(bad)
                assertThatThrownBy { load() }.isInstanceOf(Exception::class.java)
            }
        } finally { server.stop(0) }
    }
}
