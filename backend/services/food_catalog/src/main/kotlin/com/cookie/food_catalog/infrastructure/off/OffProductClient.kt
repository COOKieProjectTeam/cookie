package com.cookie.food_catalog.infrastructure.off

import com.cookie.food_catalog.application.ProductSource
import com.cookie.food_catalog.domain.*
import com.cookie.food_catalog.configuration.FoodCatalogProperties
import com.cookie.platform.web.BoundedHttpExchange
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.time.*
import java.time.format.DateTimeFormatter
import kotlin.math.max

internal const val PRODUCT_URL = "https://world.openfoodfacts.org/api/v3.6/product/"
internal const val COMMON_FIELDS = "code,product_name,product_name_ru,brands,serving_size,serving_quantity," +
    "serving_quantity_unit,quantity,product_quantity,product_quantity_unit"
private const val PRODUCT_FIELDS = "$COMMON_FIELDS,brands_tags,countries_tags,categories_tags,nutrition"

@Component
class OffHttp(private val config: FoodCatalogProperties, private val mapper: ObjectMapper, private val metrics: MeterRegistry,
    environment: org.springframework.core.env.Environment) {
    // Loopback fixture is available only in the isolated process test profile.
    private val testPort = if (environment.activeProfiles.toList() == listOf("test"))
        environment.getProperty("cookie.catalog.test-port",Int::class.java) else null
    private val http = BoundedHttpExchange(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1))
        .followRedirects(HttpClient.Redirect.NEVER).build())

    fun send(builder: HttpRequest.Builder, search: Boolean = false): JsonNode {
        if (testPort != null) {
            require(testPort in 1..65535)
            val target = builder.build().uri()
            builder.uri(URI.create("http://127.0.0.1:$testPort" + target.rawPath +
                (target.rawQuery?.let { "?$it" } ?: "")))
        } else if (config.contact.isBlank()) unavailable()
        val source = if (search) "search" else "product"
        val timeout = com.cookie.food_catalog.Deadline.limit(Duration.ofSeconds(if (search) 5 else 4))
        val request = builder.timeout(timeout).header("User-Agent", "COOKie/1.0 (" + config.contact + ")")
            .header("Accept", "application/json").build()
        val start = System.nanoTime()
        val response = try {
            http.send(request, timeout, if (search) 2097152 else 262144) { info ->
                val status = info.statusCode()
                metrics.counter("cookie.catalog.off.responses", "source", source, "status", status.toString()).increment()
                val retry = info.headers().firstValue("Retry-After").orElse(null)?.let { retrySeconds(it, Instant.now()) }
                when (status) {
                    429 -> CatalogFailure("RATE_LIMITED", 429, retry ?: 60)
                    503 -> CatalogFailure("SOURCE_UNAVAILABLE", 503, max(retry ?: 0, 30))
                    else -> null
                }
            }
        } catch (_: java.util.concurrent.ExecutionException) {
            unavailable()
        } catch (_: java.util.concurrent.TimeoutException) {
            unavailable()
        } finally {
            metrics.timer("cookie.catalog.off.latency","source",source).record(Duration.ofNanos(System.nanoTime() - start))
        }
        val status = response.statusCode()
        if (status != 200 && (search || status != 404)) unavailable()
        val root = try { mapper.readTree(response.body()) } catch (_: tools.jackson.core.JacksonException) { unavailable() }
        if (!root.isObject) unavailable()
        if (status == 404) {
            if (root.path("result").path("id").asString() == "product_not_found" ||
                root.path("errors").any { it.path("message").path("id").asString() == "product_not_found" })
                throw CatalogFailure("FOOD_NOT_FOUND", 404)
            unavailable()
        }
        return root
    }
}

internal fun retrySeconds(header: String, now: Instant): Long? =
    header.trim().toLongOrNull()?.takeIf { it >= 0 }?.coerceAtLeast(1)
        ?: runCatching { Duration.between(now, ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME)
            .toInstant()).toMillis().let { ((it + 999) / 1000).coerceAtLeast(1) } }.getOrNull()

@Component
class OffProductClient(private val http: OffHttp) : ProductSource {
    override fun fetch(code: String): Food {
        Barcode.key(code)
        val uri = URI.create(PRODUCT_URL + code + ".json?fields=" + PRODUCT_FIELDS)
        return product(http.send(HttpRequest.newBuilder(uri).GET()), code)
    }
}

internal fun product(root: JsonNode, code: String): Food {
    val result = root.path("result").path("id").asString()
    if (result == "product_not_found") throw CatalogFailure("FOOD_NOT_FOUND", 404)
    if (result != "product_found" || root.path("status").asString() !in setOf("success","success_with_warnings") ||
        !root.path("errors").isArray || root.path("errors").size() != 0) unavailable()
    val p = root.path("product")
    if (!p.path("code").isString || !Barcode.valid(p.path("code").asString()) ||
        Barcode.key(p.path("code").asString()) != Barcode.key(code)) unavailable()
    val nutrition = p.path("nutrition")
    val portion = p.portion(false)
    data class Basis(val base: Base, val nutrients: Nutrients, val serving: Portion?)
    fun parse(set: JsonNode, aggregate: Boolean = false): Basis? {
        if (set.path("preparation").asString() != "as_sold") return null
        val per = set.textValue("per")
        val unit = set.textValue("per_unit")?.lowercase()
        var serving = portion
        if (per == "serving" && set.hasNonNull("per_quantity")) {
            val quantity = set.path("per_quantity").number()?.takeIf { it.inRange() && it.signum() > 0 } ?: return null
            val basis = unit?.base() ?: return null
            serving = p.portion(false, Portion("Порция", quantity, basis)) ?: return null
        }
        val (base, amount) = when (per) {
            "100g" -> Base.G to 100.toBigDecimal()
            "100ml" -> Base.ML to 100.toBigDecimal()
            "serving" -> serving?.let { it.unit to it.amount } ?: return null
            else -> {
                val value = set.path("per").number() ?: return null
                (unit?.base() ?: return null) to value
            }
        }
        if (unit != null && unit.base() != base) return null
        // OFF may keep the aggregate basis even when no nutrient has a value.
        if (!set.has("nutrients") && !set.has("nutriments")) {
            val unspecified = set.path("unspecified_nutrients")
            if (aggregate && unspecified.isMissingNode && set.hasOnlyAggregateMetadata()) return null
            if (unspecified.isArray && !unspecified.isEmpty &&
                unspecified.all { it.isString && it.asString().isNotBlank() }) return null
            unavailable()
        }
        val values = if (set.has("nutrients")) set.path("nutrients") else set.path("nutriments")
        if (!values.isObject) unavailable()
        return Basis(base, normalize(values, "", amount) ?: return null, serving)
    }
    val chosen = parse(nutrition.path("aggregated_set"), aggregate = true) ?: run {
        val inputs = nutrition.path("input_sets")
        if (!inputs.isMissingNode && !inputs.isArray) unavailable()
        inputs.mapNotNull {
            if (!it.isObject) unavailable()
            parse(it)
        }.distinct().singleOrNull()
    }
    return chosen?.let { p.food(it.base, it.nutrients, it.serving) } ?: throw CatalogFailure("FOOD_NOT_USABLE", 422)
}

// The basis and preparation have already been checked. Extra payloads must not
// turn a malformed provider response into a normal "no nutritional data" result.
private fun JsonNode.hasOnlyAggregateMetadata() = properties().all { (field, value) ->
    when (field) {
        "preparation", "per" -> true
        "source", "per_unit" -> value.isString && value.asString().isNotBlank()
        "per_quantity" -> value.number()?.let { it.signum() > 0 && it.inRange() } == true
        else -> false
    }
}
