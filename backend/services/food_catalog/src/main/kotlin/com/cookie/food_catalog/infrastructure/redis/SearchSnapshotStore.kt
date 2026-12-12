package com.cookie.food_catalog.infrastructure.redis

import com.cookie.food_catalog.application.*
import com.cookie.food_catalog.configuration.FoodCatalogProperties
import com.cookie.food_catalog.domain.*
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import io.micrometer.core.instrument.MeterRegistry
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@Component
class SearchSnapshotStore(
    private val redis: StringRedisTemplate, private val mapper: ObjectMapper,
    private val clock: Clock, config: FoodCatalogProperties, private val metrics: MeterRegistry,
) : SnapshotStore {
    private val secret = SecretKeySpec(config.hmac.toByteArray(), "HmacSHA256")
    private val independent = config.exclusiveIp
    private val prefix = "off:v1:search:"
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private fun sign(text: String): String = encoder.encodeToString(Mac.getInstance("HmacSHA256").run {
        init(secret)
        doFinal(text.toByteArray())
    })
    override fun key(text: String) = sign("ru:RU:rank1:100:20:$text")
    private fun expired(): Nothing {
        metrics.counter("cookie.catalog.cursor.expired").increment()
        throw CatalogFailure("SEARCH_SNAPSHOT_EXPIRED",410)
    }
    private fun invalid(): Nothing = throw CatalogFailure("INVALID_CURSOR",400)
    private fun read(key: String, id: String): Snapshot? {
        val data = redis.opsForValue().get("$prefix$key:$id") ?: return null
        val snapshot = mapper.readValue(data, Snapshot::class.java)
        if (snapshot.key != key || snapshot.id != id) unavailable()
        return snapshot.takeIf { it.expires > clock.millis() }
    }
    override fun current(key: String): Snapshot? = try {
        val current = redis.opsForValue().get(prefix + key)?.let { read(key,it) }
        metrics.counter("cookie.catalog.search.cache","result",if (current == null) "miss" else "hit").increment()
        current
    } catch (_: Exception) {
        metrics.counter("cookie.catalog.search.cache","result","error").increment()
        if (independent) null else unavailable()
    }

    override fun save(key: String, result: Results): Snapshot {
        val id = UUID.randomUUID().toString()
        val snapshot = Snapshot(id,key,clock.millis() + 600000,result)
        return try {
            val ttl = Duration.ofSeconds(600)
            val data = mapper.writeValueAsString(snapshot)
            metrics.summary("cookie.catalog.snapshot.bytes").record(data.toByteArray().size.toDouble())
            redis.opsForValue().set("$prefix$key:$id",data,ttl)
            redis.opsForValue().set(prefix + key,id,ttl)
            snapshot
        } catch (_: Exception) {
            if (!independent) unavailable()
            snapshot.copy(id = "", results = result.copy(partial = true))
        }
    }

    override fun cursor(snapshot: Snapshot, offset: Int): String {
        val payload = encoder.encodeToString("${snapshot.id}:$offset:${snapshot.expires}".toByteArray())
        return "$payload." + sign(snapshot.key + "." + payload)
    }

    override fun resume(key: String, cursor: String): Pair<Snapshot, Int> {
        val payload = cursor.substringBefore('.')
        if (cursor.length > 512 || !MessageDigest.isEqual(sign("$key.$payload").toByteArray(),
            cursor.substringAfter('.', "").toByteArray())) invalid()
        val fields = String(Base64.getUrlDecoder().decode(payload)).split(':')
        val expiry = fields[2].toLong()
        if (expiry <= clock.millis()) expired()
        val snapshot = read(key, fields[0]) ?: expired()
        if (snapshot.expires != expiry) expired()
        return snapshot to fields[1].toInt()
    }
}
