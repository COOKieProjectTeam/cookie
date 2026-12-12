package com.cookie.recipe.domain

import java.text.Normalizer
import java.util.UUID

data class Ingredient(val id: UUID, val name: String, val state: String, val baseUnit: String)

fun normalize(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFC)
    .lowercase().replace('ё', 'е').trim().replace(Regex("""(?U)\s+"""), " ")
    .replace(Regex("""(?<=\d),(?=\d)"""), ".")
