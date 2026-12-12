package com.cookie.food_catalog

import com.cookie.food_catalog.configuration.FoodCatalogProperties
import com.cookie.food_catalog.infrastructure.off.FileBudget
import com.cookie.food_catalog.infrastructure.off.OffRequestBudget
import com.cookie.food_catalog.infrastructure.redis.SearchSnapshotStore
import com.cookie.food_catalog.application.Results
import com.cookie.food_catalog.application.Search
import com.cookie.food_catalog.domain.*
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.data.redis.core.StringRedisTemplate
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.util.UUID

class FoodCatalogRecoveryE2eTest {
    private fun provision(dir: Path) {
        Files.createFile(dir.resolve("budget.lock"))
        for (endpoint in listOf("search","product")) Files.writeString(dir.resolve(endpoint),"v1 0 0 0 false\n")
    }

    @Test fun journalSurvivesRestartAndDoesNotStoreQuery(@TempDir dir: Path) {
        provision(dir)
        val properties = FoodCatalogProperties().apply {
            exclusiveIp = true
            journal = dir.toString()
            hmac = UUID.randomUUID().toString()
        }
        // No connection factory. This branch must work even when no Redis client can be initialized.
        val unavailable = StringRedisTemplate()
        val store = SearchSnapshotStore(unavailable, JsonMapper.builder().build(), Clock.systemUTC(), properties, SimpleMeterRegistry())
        var calls = 0
        fun instance() = Search({
            calls++
            Results(List(30) { Food(it.toString(),"PrivateMarker",null,Base.G,
                Nutrients(1.toBigDecimal(),null,null,null,null,null),null,null,"GENERIC") },false)
        },store,OffRequestBudget(unavailable,properties,SimpleMeterRegistry()))
        repeat(6) {
            val page = instance().page("QueryMarker", null)
            assertThat(page.partial).isTrue()
            assertThat(page.items).hasSize(20)
            assertThat(page.next).isNull()
        }
        assertThatThrownBy { instance().page("QueryMarker", null) }.hasMessage("RATE_LIMITED")
        assertThat(calls).isEqualTo(6)
        assertThat(Files.readString(dir.resolve("search"))).doesNotContain("PrivateMarker","QueryMarker")
        Files.writeString(dir.resolve("search"),"corrupt")
        assertThatThrownBy { instance().page("QueryMarker",null) }.hasMessage("SOURCE_UNAVAILABLE")
        assertThat(calls).isEqualTo(6)
    }

    @Test fun competingJvmCannotReplaceAnOutstandingReservation(@TempDir dir: Path) {
        provision(dir)
        val journal = FileBudget(dir.toString())
        assertThat(journal.update("search","first","reserve",0,6)).isZero()
        val source = Files.writeString(dir.resolve("HoldLock.java"), """
            import java.nio.file.*;
            import java.nio.channels.FileChannel;
            class HoldLock {
                public static void main(String[] args) throws Exception {
                    try (var channel = FileChannel.open(Path.of(args[0]), StandardOpenOption.WRITE);
                         var lock = channel.lock()) {
                        System.out.println("locked");
                        System.in.read();
                    }
                }
            }
        """.trimIndent())
        val javaBin = Path.of(System.getProperty("java.home"),"bin","java")
        val peer = ProcessBuilder(javaBin.toString(),source.toString(),dir.resolve("budget.lock").toString()).start()
        try {
            val reader = peer.inputReader()
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(15)).until { reader.ready() }
            assertThat(reader.readLine()).isEqualTo("locked")
            assertThatThrownBy { journal.update("search","first","limited",120,6) }
                .isInstanceOf(IllegalArgumentException::class.java)
            peer.outputStream.close()
            assertThat(peer.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue()
            assertThat(peer.exitValue()).isZero()
            assertThat(FileBudget(dir.toString()).update("search","second","reserve",0,6)).isNegative()
        } finally {
            if (peer.isAlive) peer.destroyForcibly().waitFor()
        }
    }

    @Test fun unresolvedFileReservationNeverExpiresIntoPermission(@TempDir dir: Path) {
        provision(dir)
        Files.writeString(dir.resolve("search"),"v1 1 0 0 false\n1 lost 9001")
        assertThat(FileBudget(dir.toString()).update("search","other","reserve",0,6)).isEqualTo(-2)
    }

    @Test fun sharedCooldownPersistsAndSlotsAreBounded(@TempDir dir: Path) {
        provision(dir)
        fun update(id: String, action: String) = FileBudget(dir.toString()).update("product",id,action,90,12)
        assertThat(update("one","reserve")).isZero()
        assertThat(update("two","reserve")).isEqualTo(-1)
        assertThat(update("one","limited")).isGreaterThanOrEqualTo(90000L)
        assertThat(update("four","reserve")).isGreaterThan(60)
    }

    @Test fun firstRetryAfterIncludesTheJournalWindow(@TempDir dir: Path) {
        provision(dir)
        val config = FoodCatalogProperties().apply { exclusiveIp = true; journal = dir.toString() }
        fun fail(key: String) = catchThrowable {
            OffRequestBudget(StringRedisTemplate(),config,SimpleMeterRegistry()).load<Int>("search",key,{ null }) {
                throw CatalogFailure("RATE_LIMITED",429,1)
            }
        } as CatalogFailure
        val first = fail("first")
        assertThat(first.retry).isBetween(2L,4L)
        assertThat(fail("peer").retry).isLessThanOrEqualTo(first.retry!!)
        Files.writeString(dir.resolve("search"),"v1 0 0 0 false\n" +
            (1..5).joinToString("\n") { System.currentTimeMillis().toString() + " owner$it 0" })
        assertThat(fail("sixth").retry).isBetween(59L,60L)
        assertThat(fail("peer").retry).isBetween(59L,60L)
    }

    @Test fun errorStatusSurvivesLargeAndTruncatedBodies(@TempDir dir: Path) {
        provision(dir)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1",0),0)
        val requests = java.util.concurrent.atomic.AtomicInteger()
        server.executor = java.util.concurrent.Executor { Thread.startVirtualThread(it) }
        server.createContext("/") { exchange ->
            val code = if (exchange.requestURI.path.contains("/search")) 503 else 429
            requests.incrementAndGet()
            exchange.responseHeaders.add("Retry-After","90")
            exchange.sendResponseHeaders(code,262145)
            try {
                exchange.responseBody.write(ByteArray(if (code == 429) 262145 else 1))
                exchange.responseBody.flush()
            }
            catch (_: java.io.IOException) { /* response cancelled after headers */ }
            finally { exchange.close() }
        }
        server.start()
        try {
            val config = FoodCatalogProperties().apply { exclusiveIp = true; journal = dir.toString() }
            val env = org.springframework.mock.env.MockEnvironment().apply {
                setActiveProfiles("test")
                setProperty("cookie.catalog.test-port",server.address.port.toString())
            }
            val http = com.cookie.food_catalog.infrastructure.off.OffHttp(config,JsonMapper.builder().build(),SimpleMeterRegistry(),env)
            for ((source,code) in listOf("product" to 429,"search" to 503)) {
                repeat(2) { attempt ->
                    val failure = catchThrowable {
                        OffRequestBudget(StringRedisTemplate(),config,SimpleMeterRegistry()).load(source,"key$attempt",{ null }) {
                            http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("https://example.invalid/$source")), source=="search")
                        }
                    }
                    assertThat(failure).isInstanceOf(CatalogFailure::class.java)
                    assertThat((failure as CatalogFailure).status).isEqualTo(code)
                    if (attempt == 0) assertThat(failure.retry).describedAs(source).isEqualTo(90)
                    else assertThat(failure.retry).describedAs(source).isBetween(89L,90L)
                }
            }
            assertThat(requests.get()).isEqualTo(2)
        } finally { server.stop(0) }
    }


    @Test fun journalWaitsForBriefContentionBeforeRecordingOutcome(@TempDir dir: Path) {
        provision(dir)
        val journal = FileBudget(dir.toString())
        assertThat(journal.update("search","call","reserve",0,6)).isZero()
        val path = dir.resolve("budget.lock")
        java.nio.channels.FileChannel.open(path, java.nio.file.StandardOpenOption.WRITE).use { channel ->
            val lock = channel.lock()
            val release = Thread.startVirtualThread { Thread.sleep(80); lock.release() }
            try {
                assertThat(journal.update("search","call","limited",90,6)).isEqualTo(90000L)
            } finally { release.join() }
        }
        assertThat(journal.update("search","peer","reserve",0,6)).isBetween(89L,90L)
    }

    @Test fun journalWindowCoversSubmissionAfterReservation(@TempDir dir: Path) {
        provision(dir)
        val journal = FileBudget(dir.toString())
        journal.update("search","call","reserve",0,6)
        Thread.sleep(60)
        val sent = System.currentTimeMillis()
        journal.update("search","call","success",0,6)
        val recorded = Files.readAllLines(dir.resolve("search"))[1].substringBefore(' ').toLong()
        assertThat(recorded).isGreaterThanOrEqualTo(sent)
    }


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
