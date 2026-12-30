package com.cookie.food_catalog.infrastructure.off

import com.cookie.food_catalog.domain.*
import com.cookie.food_catalog.application.SearchSource
import com.cookie.food_catalog.application.Results
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpRequest

@Component
class OffSearchClient(private val http: OffHttp, private val mapper: ObjectMapper,
    private val metrics: MeterRegistry) : SearchSource {
    override fun fetch(query: SearchQuery): Results {
        val fields = "$COMMON_FIELDS,categories,countries,nutrition_data_per,nutriments".split(",")
        val data = mapper.writeValueAsBytes(mapOf("q" to query.expression(), "fields" to fields,
            "langs" to listOf("ru"), "page_size" to 100))
        val root = http.send(HttpRequest.newBuilder(URI.create("https://search.openfoodfacts.org/search"))
            .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofByteArray(data)), true)
        val result = parseSearch(root, query)
        metrics.summary("cookie.catalog.candidates").record(root.path("hits").size().toDouble())
        metrics.summary("cookie.catalog.usable").record(result.foods.size.toDouble())
        return result
    }
}

internal fun parseSearch(root: JsonNode, query: SearchQuery): Results {
    val hits = root.path("hits")
    val count = root.path("count")
    if (!hits.isArray || !count.isIntegralNumber || count.asLong() < hits.size() ||
        !root.path("timed_out").isBoolean || root.path("timed_out").asBoolean() ||
        root.path("error").isObject || root.path("errors").size() > 0 ||
        hits.size() == 0 && count.asLong() != 0L) unavailable()
    var damaged = 0
    val foods = hits.take(100).mapNotNull { p ->
        val values = p.path("nutriments")
        if (!p.isObject || !p.path("code").isString || !Barcode.valid(p.path("code").asString()) ||
            (!values.isMissingNode && !values.isNull && !values.isObject)) {
            damaged++
            return@mapNotNull null
        }
        val invalidNutrition = listOf("energy-kcal","energy-kj","fat","proteins","carbohydrates",
            "carbohydrates-total","fiber").any { nutrient ->
            listOf("_100g","_serving").any { suffix ->
                val field = values.path(nutrient + suffix)
                !field.isMissingNode && !field.isNull && field.number() == null
            }
        }
        if (invalidNutrition || listOf("product_name_ru","product_name","nutrition_data_per").any {
                p.has(it) && !p.path(it).isNull && !p.path(it).isString
            } || p.textValue("nutrition_data_per")?.let { it !in setOf("100ml","100g","serving") } == true) {
            damaged++
            return@mapNotNull null
        }
        val serving = p.portion(false)
        val base = when (p.textValue("nutrition_data_per")) {
            "100g" -> Base.G
            "100ml" -> Base.ML
            "serving" -> serving?.unit
            else -> null
        } ?: return@mapNotNull null
        val n = normalize(values,"_100g",100.toBigDecimal()) ?: if (p.textValue("nutrition_data_per") == "serving" &&
            serving != null && !values.hasNonNull("energy-kcal_100g") && !values.hasNonNull("energy-kj_100g"))
            normalize(values,"_serving",serving.amount) else null
        n?.let { p.food(base,it) }
    }
    if (damaged > 0 && damaged == minOf(hits.size(), 100)) unavailable()
    val partial = damaged > 0 || root.path("partial").asBoolean(false) ||
        hits.size().toLong() < minOf(100L, count.asLong()) || root.path("_shards").path("failed").asInt(0) > 0
    return Results(query.rank(foods),partial)
}
