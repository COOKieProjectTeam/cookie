package com.cookie.food_catalog.infrastructure.redis

import com.cookie.food_catalog.application.CardCache
import com.cookie.food_catalog.domain.Food
import com.cookie.food_catalog.domain.unavailable
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.time.Duration

@Component
class OffCache(private val redis: StringRedisTemplate, private val mapper: ObjectMapper,
    private val metrics: MeterRegistry) : CardCache {
    override fun read(key: String): Food? = try {
        val value = redis.opsForValue().get(key)
        metrics.counter("cookie.catalog.cards", "result", if (value == null) "miss" else "hit").increment()
        value?.let { mapper.readValue(it, Food::class.java) }
    } catch (_: Exception) { unavailable() }
    override fun save(key: String, food: Food) {
        redis.opsForValue().set(key, mapper.writeValueAsString(food), Duration.ofHours(1))
    }
}
