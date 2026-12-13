package com.cookie.recipe

import com.cookie.recipe.client.RecipeRemoteException
import com.cookie.recipe.client.RecipeSnapshotClient
import com.cookie.recipe.client.generated.model.RecipeResolveInput
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Tag
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.junit.jupiter.api.assertThrows

@Tag("integration")
class SnapshotBoundariesTest {
    @ParameterizedTest
    @ValueSource(strings=["RECIPE_VERSION_CONFLICT","SESSION_NOT_COMPLETED","html","empty","duplicate","broken","mismatch","no-header"])
    fun clientDistinguishesErrorsWithoutLeakingUpstreamBodies(kind: String) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val count = AtomicInteger()
        val id = UUID.randomUUID()
        val status = if (kind=="html" || kind=="empty") 502 else 409
        val body = when (kind) {
            "html" -> "<html>private upstream</html>"
            "empty" -> ""
            "RECIPE_VERSION_CONFLICT" -> """{"code":"$kind","requestId":"$id","details":{"currentVersion":"3"}}"""
            else -> """{"code":"$kind","requestId":"$id"}"""
        }.toByteArray()
        server.createContext("/") { exchange ->
            count.incrementAndGet()
            exchange.use {
                it.requestBody.readAllBytes()
                it.responseHeaders.add("Content-Type","application/json")
                when (kind) {
                    "duplicate" -> repeat(2) { _ -> it.responseHeaders.add("X-Request-Id", id.toString()) }
                    "broken" -> it.responseHeaders.add("X-Request-Id", "malformed")
                    "mismatch" -> it.responseHeaders.add("X-Request-Id", UUID.randomUUID().toString())
                    "no-header" -> Unit
                    else -> it.responseHeaders.add("X-Request-Id", id.toString())
                }
                it.sendResponseHeaders(status,if (body.isEmpty()) -1L else body.size.toLong())
                if (body.isNotEmpty()) it.responseBody.write(body)
            }
        }
        server.start()
        try {
            val client = RecipeSnapshotClient(URI("http://127.0.0.1:${server.address.port}"),true)
            val failure = assertThrows<RecipeRemoteException> {
                client.resolve(RecipeResolveInput(cookingSessionId=UUID.randomUUID()),"workload","delegated")
            }
            check(failure.status == status)
            when (kind) {
                "broken", "duplicate" -> check(failure.code == null && failure.requestId == null)
                "mismatch" -> check(failure.code == null && failure.requestId != null && failure.requestId != id)
                else -> check(failure.requestId == id && failure.code == kind.takeIf { status == 409 })
            }
            if (kind == "RECIPE_VERSION_CONFLICT") {
                check(failure.currentVersion == 3L && failure.details == mapOf("currentVersion" to "3"))
            } else {
                check(failure.currentVersion == null && failure.details.isEmpty())
            }
            check(failure.cause==null && !failure.message.orEmpty().contains("private"))
            check(count.get()==1)
        } finally { server.stop(0) }
    }

    @ParameterizedTest
    @ValueSource(ints=[202,302])
    fun unexpectedStatusesAreNotSnapshots(status: Int) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val count = AtomicInteger()
        server.createContext("/") { exchange ->
            count.incrementAndGet()
            exchange.use {
                it.requestBody.readAllBytes()
                it.responseHeaders.add("Location","/other")
                it.sendResponseHeaders(status,-1)
            }
        }
        server.start()
        try {
            val client = RecipeSnapshotClient(URI("http://127.0.0.1:${server.address.port}"),true)
            val exception = assertThrows<IllegalArgumentException> {
                client.resolve(RecipeResolveInput(cookingSessionId=UUID.randomUUID()),"workload","delegated")
            }
            check(exception.message=="Unexpected Recipe response status" && count.get()==1)
        } finally { server.stop(0) }
    }

    @ParameterizedTest
    @ValueSource(longs=[0,1048576])
    fun rejectsOversizeWithoutDrainingSlowTail(length: Long) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        server.createContext("/") { exchange ->
            calls.incrementAndGet()
            exchange.use {
                check(it.requestHeaders.getFirst("traceparent")=="test-trace")
                it.requestBody.readAllBytes()
                it.sendResponseHeaders(200,length)
                if (length==0L) it.responseBody.write(ByteArray(524289))
                it.responseBody.flush()
                release.await(8,TimeUnit.SECONDS)
            }
        }
        server.start()
        try {
            val client = RecipeSnapshotClient(URI("http://127.0.0.1:${server.address.port}"),true)
            assertThrows<IllegalArgumentException> {
                client.resolve(RecipeResolveInput(cookingSessionId=UUID.randomUUID()),"workload","delegated","test-trace")
            }
            check(calls.get()==1)
        } finally { release.countDown(); server.stop(0) }
    }
}
