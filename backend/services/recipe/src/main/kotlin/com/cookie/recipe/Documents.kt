package com.cookie.recipe

import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

typealias Document = Map<String, Any>

fun sha(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
fun ObjectMapper.node(doc: Any): JsonNode = valueToTree(doc)
@Suppress("UNCHECKED_CAST")
fun ObjectMapper.document(doc: Any): Document = convertValue(doc, Map::class.java) as Document
fun JsonNode.text(k: String) = path(k).asString("")
fun JsonNode.id(k: String): UUID = UUID.fromString(text(k))
fun JsonNode.rows(k: String) = path(k).toList()
fun JsonNode.canonical(): Any? = when {
    isObject -> propertyNames().sorted().associateWith { path(it).canonical() }
    isArray -> toList().map { it.canonical() }
    isNull -> null
    else -> this
}
fun ObjectMapper.digest(doc: Any) = sha(writeValueAsBytes(node(doc).canonical()))
fun expect(version: Long, expected: Long) {
    if (version != expected) throw RecipeFailure("EDIT_VERSION_MISMATCH", 412)
}
