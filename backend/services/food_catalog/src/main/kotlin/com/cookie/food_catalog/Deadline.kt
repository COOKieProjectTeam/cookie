package com.cookie.food_catalog

import com.cookie.food_catalog.domain.unavailable
import java.time.Duration
import java.util.concurrent.*

/** Bound the complete operation, including JDBC, JWKS and local coordination. */
internal object Deadline {
    private val end = ThreadLocal<Long>()
    fun limit(maximum: Duration): Duration {
        val remaining = end.get()?.let { Duration.ofNanos(it - System.nanoTime()) } ?: maximum
        if (remaining.toMillis() < 1) unavailable()
        return minOf(maximum, remaining)
    }
    fun <T> run(block: () -> T): T {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        val task = FutureTask {
            end.set(deadline)
            try { block() } finally { end.remove() }
        }
        Thread.startVirtualThread(task)
        return try { task.get((deadline - System.nanoTime()).coerceAtLeast(1),TimeUnit.NANOSECONDS) }
        catch (e: ExecutionException) { throw e.cause ?: e }
        finally { if (!task.isDone) task.cancel(true) }
    }
}
