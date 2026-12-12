package com.cookie.identity.messaging

import com.cookie.identity.persistence.JdbcOutboxRepository
import com.cookie.identity.persistence.OutboxBacklogSnapshot
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension

class OutboxMetricsTest {
    @Test
    fun `publishes bounded-cardinality backlog and outcome signals`() {
        val repository = mock(JdbcOutboxRepository::class.java)
        `when`(repository.backlogSnapshot()).thenReturn(OutboxBacklogSnapshot(7, 12.345))
        val registry = SimpleMeterRegistry()
        val metrics = OutboxMetrics(repository, registry)

        metrics.refreshBacklog()
        metrics.recordPublishAttempt("account.activated")
        metrics.recordPublishSuccess("account.activated")

        assertThat(registry.get("cookie.identity.outbox.pending").gauge().value()).isEqualTo(7.0)
        assertThat(registry.get("cookie.identity.outbox.oldest.age.seconds").gauge().value()).isEqualTo(12.345)
        assertThat(
            registry.get("cookie.identity.outbox.publish")
                .tags("event.type", "account.activated", "outcome", "attempt")
                .counter()
                .count(),
        ).isEqualTo(1.0)
    }

    @Test
    @ExtendWith(OutputCaptureExtension::class)
    fun `backlog failure logs only the type and preserves the last snapshot`(output: CapturedOutput) {
        val repository = mock(JdbcOutboxRepository::class.java)
        `when`(repository.backlogSnapshot())
            .thenReturn(OutboxBacklogSnapshot(7, 12.345))
            .thenThrow(IllegalStateException("synthetic-query-detail", RuntimeException("synthetic-row-detail")))
        val registry = SimpleMeterRegistry()
        val metrics = OutboxMetrics(repository, registry)

        metrics.refreshBacklog()
        metrics.refreshBacklog()

        assertThat(output.all).doesNotContain("synthetic-").contains("IllegalStateException")
        assertThat(registry.get("cookie.identity.outbox.pending").gauge().value()).isEqualTo(7.0)
        assertThat(registry.get("cookie.identity.outbox.oldest.age.seconds").gauge().value()).isEqualTo(12.345)
    }
}
