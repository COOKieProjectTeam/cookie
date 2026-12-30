package com.cookie.recipe.operator

import com.cookie.recipe.*
import com.cookie.recipe.config.RecipeProperties
import com.cookie.recipe.domain.Output
import com.cookie.recipe.domain.PortionPolicy
import java.net.URI
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

@Component
@OperatorOnly
class EditorialSchema(private val mapper: ObjectMapper, properties: RecipeProperties = RecipeProperties()) {
    private val photoHosts = properties.photoHosts.map { it.lowercase() }.toSet()
    private val schema = checkNotNull(javaClass.getResourceAsStream("/recipe-document-v2.schema.json")).use { mapper.readTree(it) }

    fun validate(document: JsonNode) {
        if (mapper.writeValueAsBytes(document).size > 262144) throw RecipeFailure("DOCUMENT_TOO_LARGE", 413)
        require(document.path("formatVersion").asInt() == 2 || !document.has("planningProfiles"))
        checkField(document, schema, 0)
        for (variant in document.rows("variants")) {
            val policy = variant.get("portionPolicy") ?: continue
            require(document.path("formatVersion").asInt() == 2)
            mapper.treeToValue(policy, PortionPolicy::class.java)
                .planningHalves(mapper.treeToValue(variant.path("serving"), Output::class.java))
        }
        document.get("photoUrl")?.let {
            require(document.path("formatVersion").asInt() == 2)
            val photo = URI.create(it.asString())
            require(photo.scheme == "https" && photo.host?.lowercase() in photoHosts &&
                photo.rawAuthority == photo.host && photo.rawQuery == null && photo.rawFragment == null &&
                photo.rawPath.length > 1)
        }
    }

    private fun checkField(node: JsonNode, definition: JsonNode, depth: Int) {
        require(depth <= 32)
        val spec = if (definition.has("\$ref")) schema.at(definition.text("\$ref").drop(1)) else definition
        when (spec.text("type")) {
            "object" -> {
                require(node.isObject && spec.rows("required").all { node.has(it.asString()) })
                for (key in node.propertyNames()) checkField(node.path(key),spec.path("properties").path(key),depth+1)
            }
            "array" -> {
                require(node.isArray && node.size() <= spec.path("maxItems").asInt())
                node.forEach { checkField(it,spec.path("items"),depth+1) }
            }
            "integer" -> require(node.isIntegralNumber && node.canConvertToInt())
            "boolean" -> require(node.isBoolean)
            "string" -> {
                require(node.isString && node.asString().isNotBlank() && '\u0000' !in node.asString())
                if (spec.has("maxLength")) require(node.asString().length <= spec.path("maxLength").asInt())
                if (spec.has("pattern")) require(node.asString().matches(Regex(spec.text("pattern"))))
            }
            else -> throw RecipeFailure("UNKNOWN_FIELD")
        }
        if (spec.has("enum")) require(spec.rows("enum").any { it.asString() == node.asString() })
    }

    fun missing(doc: JsonNode) = schema.path("properties").propertyNames()
        .filter { it !in setOf("storage", "reheating", "planningProfiles", "photoUrl") && !doc.has(it) }
}
