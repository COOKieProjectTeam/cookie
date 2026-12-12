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
                Nutrients(1.toBigDecimal(),null,null,null,null,null),null,null,"GENERIC",null) },false)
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
}
