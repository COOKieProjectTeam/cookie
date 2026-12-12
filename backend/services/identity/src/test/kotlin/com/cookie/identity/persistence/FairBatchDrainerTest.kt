package com.cookie.identity.persistence

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.dao.QueryTimeoutException

class FairBatchDrainerTest {
    @Test
    fun `gives every cleaner a turn before returning to a backlog`() {
        val calls = IntArray(4)
        val cleaners = calls.indices.map { index ->
            {
                calls[index] += 1
                10
            }
        }

        val totals = FairBatchDrainer(batchSize = 10, maxBatches = 4, maxRunDurationNanos = 1_000_000)
            .drain(cleaners)

        assertThat(calls.toList()).containsExactly(1, 1, 1, 1)
        assertThat(totals).containsExactly(10, 10, 10, 10)
    }

    @Test
    fun `stops polling a cleaner after its short final batch`() {
        val calls = IntArray(2)

        val totals = FairBatchDrainer(batchSize = 10, maxBatches = 20, maxRunDurationNanos = 1_000_000)
            .drain(
                listOf(
                    { if (calls[0]++ == 0) 10 else 3 },
                    { calls[1] += 1; 0 },
                ),
            )

        assertThat(calls.toList()).containsExactly(2, 1)
        assertThat(totals).containsExactly(13, 0)
    }

    @Test
    fun `honours the monotonic time budget`() {
        var tick = 0L
        var calls = 0
        val drainer = FairBatchDrainer(
            batchSize = 10,
            maxBatches = 20,
            maxRunDurationNanos = 4,
            nanoTime = { tick++ },
        )

        drainer.drain(listOf({ calls += 1; 10 }))

        assertThat(calls).isEqualTo(1)
    }

    @Test
    fun `resumes after the last attempted cleaner when every tick exhausts the time budget`() {
        var tick = 0L
        val drainer = FairBatchDrainer(batchSize = 10, maxBatches = 3, maxRunDurationNanos = 5) { tick }
        val cleaners = List<() -> Int>(3) { { tick += 5; 10 } }

        assertThat(drainer.drain(cleaners)).containsExactly(10, 0, 0)
        assertThat(drainer.drain(cleaners)).containsExactly(0, 10, 0)
        assertThat(drainer.drain(cleaners)).containsExactly(0, 0, 10)
        assertThat(drainer.drain(cleaners)).containsExactly(10, 0, 0)
    }

    @Test
    fun `counts a failed batch and retries that cleaner only on the next tick`() {
        val drainer = FairBatchDrainer(batchSize = 10, maxBatches = 3, maxRunDurationNanos = 5) { 0L }
        var attempts = 0
        val cleaners = listOf(
            {
                if (attempts++ == 0) throw QueryTimeoutException("synthetic timeout")
                4
            },
            { 10 },
        )

        assertThat(drainer.drain(cleaners)).containsExactly(0, 20)
        assertThat(attempts).isEqualTo(1)
        assertThat(drainer.drain(cleaners)).containsExactly(4, 20)
        assertThat(attempts).isEqualTo(2)
    }

    @Test
    fun `stops on an interrupted database wait and restores the interrupt flag`() {
        val drainer = FairBatchDrainer(batchSize = 10, maxBatches = 2, maxRunDurationNanos = 5) { 0L }
        try {
            val result = drainer.drain(
                listOf(
                    { throw QueryTimeoutException("cancelled", InterruptedException()) },
                    { error("Another batch started after cancellation") },
                ),
            )
            assertThat(Thread.currentThread().isInterrupted).isTrue()
            assertThat(result).containsExactly(0, 0)
        } finally {
            Thread.interrupted()
        }
    }
}
