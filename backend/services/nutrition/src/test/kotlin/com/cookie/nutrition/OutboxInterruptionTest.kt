package com.cookie.nutrition

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.nats.client.JetStream
import io.nats.client.api.PublishAck
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito.*
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class OutboxInterruptionTest {
    @Test fun `configuration string omits credentials`() {
        val settings = NutritionProperties(natsTruststorePassword = "synthetic-password")
        assertThat(settings.toString()).doesNotContain("synthetic-password")
    }

    private fun batch() = List(2) { NutritionOutbox.Claim(UUID.randomUUID(), UUID.randomUUID(),
        "cookie.events.nutrition.day.changed.v3", "{}", 1) }

    @Test fun `a cold broker outage consumes one connection attempt for the entire batch`() {
        val nats = mock(NatsJetStreamConnection::class.java)
        `when`(nats.jetStream()).thenThrow(IllegalStateException("offline"))
        val metrics = SimpleMeterRegistry()
        val publisher = spy(NutritionOutbox(mock(JdbcTemplate::class.java), nats, metrics))
        val claims = batch()
        doReturn(claims).`when`(publisher).claim()
        publisher.publishAvailable()
        verify(nats, times(1)).jetStream()
        claims.forEach { verify(publisher).release(it) }
        for (outcome in listOf("attempt", "failure")) {
            assertThat(metrics.get("cookie.nutrition.outbox.publish").tags("event.type", "nutrition.day.changed",
                "outcome", outcome).counter().count()).isEqualTo(2.0)
        }
    }

    @Test fun `interrupt flag during submission leaves the rest of the batch for recovery`() {
        var submissions = 0
        val stream = mock(JetStream::class.java) { invocation ->
            if (invocation.method.name == "publishAsync") {
                submissions++
                Thread.currentThread().interrupt()
                error("interrupted client")
            }
            RETURNS_DEFAULTS.answer(invocation)
        }
        val nats = mock(NatsJetStreamConnection::class.java)
        `when`(nats.jetStream()).thenReturn(stream)
        val publisher = spy(NutritionOutbox(mock(JdbcTemplate::class.java), nats, SimpleMeterRegistry()))
        doReturn(batch()).`when`(publisher).claim()
        try {
            publisher.publishAvailable()
            assertThat(Thread.currentThread().isInterrupted).isTrue()
        } finally { Thread.interrupted() }
        assertThat(submissions).isOne()
    }

    @Test fun `release failure does not erase interrupted publisher status`() {
        val future=object : CompletableFuture<PublishAck>() {
            override fun get(timeout:Long,unit:TimeUnit):PublishAck = throw InterruptedException("synthetic interrupt")
        }
        val stream=mock(JetStream::class.java) { invocation ->
            if(invocation.method.name=="publishAsync") future else RETURNS_DEFAULTS.answer(invocation)
        }
        val nats=mock(NatsJetStreamConnection::class.java)
        `when`(nats.jetStream()).thenReturn(stream)
        val publisher=spy(NutritionOutbox(mock(JdbcTemplate::class.java),nats,SimpleMeterRegistry()))
        val claim=NutritionOutbox.Claim(UUID.randomUUID(),UUID.randomUUID(),"cookie.events.nutrition.day.changed.v1","{}",1)
        doReturn(listOf(claim)).`when`(publisher).claim()
        doThrow(IllegalStateException("synthetic release failure")).`when`(publisher).release(claim)
        try {
            publisher.publishAvailable()
            assertThat(Thread.currentThread().isInterrupted).isTrue()
        } finally { Thread.interrupted() }
    }
}
