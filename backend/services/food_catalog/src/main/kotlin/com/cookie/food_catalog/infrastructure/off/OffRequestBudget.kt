package com.cookie.food_catalog.infrastructure.off

import com.cookie.food_catalog.application.Budget
import com.cookie.food_catalog.configuration.FoodCatalogProperties
import com.cookie.food_catalog.domain.*
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.core.io.ClassPathResource
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.stereotype.Component
import java.time.Duration
import java.util.UUID
import java.util.concurrent.*

@Component
class OffRequestBudget(
    private val redis: StringRedisTemplate, config: FoodCatalogProperties, private val metrics: MeterRegistry,
) : Budget {
    private val flights = ConcurrentHashMap<String, CompletableFuture<Any>>()
    private val script = DefaultRedisScript<Long>().apply {
        setLocation(ClassPathResource("budget.lua"))
        setResultType(Long::class.javaObjectType)
    }
    private val prefix = "off:{${config.egress}}:"
    private val journal = config.journal.takeIf { it.isNotBlank() }?.let { FileBudget(it) }

    // Probe the provisioned state in the background. Readiness never reserves a call.
    @Volatile private var lastHealthy = 0L

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 1000)
    fun probe() {
        val healthy = try {
            if (journal != null) journal.ready()
            else redis.execute(script, listOf(prefix + "initialized"), "probe") == 1L
        } catch (_: Exception) { false }
        lastHealthy = if (healthy) System.nanoTime() else 0L
    }

    fun ready(): Boolean = lastHealthy.let { it != 0L && System.nanoTime() - it < TimeUnit.SECONDS.toNanos(4) }

    @Suppress("UNCHECKED_CAST")
    override fun <T : Any> load(source: String, key: String, cached: () -> T?, request: () -> T): T {
        val promise = CompletableFuture<Any>()
        flights.putIfAbsent(key, promise)?.let {
            try { return it.get(7, TimeUnit.SECONDS) as T }
            catch (e: ExecutionException) { throw e.cause ?: e }
        }
        try {
            val deadline = System.nanoTime() + com.cookie.food_catalog.Deadline.limit(Duration.ofMillis(7500)).toNanos()
            val limit = if (source == "product") 12 else 6
            val keys = listOf(prefix + "initialized")
            var attempts = 0
            while (System.nanoTime() < deadline && attempts < 2) {
                val owner = UUID.randomUUID().toString()
                fun update(action: String, delay: Long = 0): Long = try {
                    journal?.update(source, owner, action, delay, limit)
                        ?: redis.execute(script, keys, action, owner, delay.toString(), limit.toString(),
                            ThreadLocalRandom.current().nextLong(2000,4001).toString(), source)
                } catch (_: Exception) { unavailable() }
                cached()?.let { promise.complete(it); return it }
                if (System.nanoTime() >= deadline) unavailable()
                val status = update("reserve")
                if (status == -1L) { Thread.sleep(80); continue }
                if (status < -2L) throw CatalogFailure("SOURCE_UNAVAILABLE", 503, -2L - status)
                if (status < 0) unavailable()
                if (status > 0) {
                    metrics.counter("cookie.catalog.off.denied","source",source).increment()
                    throw CatalogFailure("RATE_LIMITED", 429, status)
                }
                metrics.counter("cookie.catalog.off.reserved","source",source).increment()
                attempts++
                try {
                    // Another process may have committed between our first read and acquisition.
                    val value = cached() ?: request()
                    if (update("success") == -2L) unavailable()
                    promise.complete(value)
                    return value
                } catch (e: Exception) {
                    val failure = e as? CatalogFailure
                    if (failure?.status in listOf(404,422)) update("success")
                    else {
                        val retry = failure?.retry ?: 0L
                        val wait = update(if (failure?.status == 429) "limited" else "failure", retry)
                        metrics.counter("cookie.catalog.off.cooldown", "source", source).increment()
                        if (wait < 0) unavailable()
                        if (failure != null && (failure.status == 429 || retry > 0)) {
                            throw CatalogFailure(failure.code, failure.status, (wait + 999) / 1000)
                        }
                        if (attempts == 1 && wait in 1..4000 &&
                            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(wait + 4100) < deadline && source == "product") {
                            Thread.sleep(wait)
                            continue
                        }
                    }
                    throw e
                }
            }
            unavailable()
        } catch (e: Exception) {
            promise.completeExceptionally(e)
            throw e
        } finally { flights.remove(key, promise) }
    }
}
