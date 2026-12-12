package com.cookie.food_catalog.application

import com.cookie.food_catalog.domain.*
import java.util.UUID

fun interface Access { fun check(user: UUID) }
fun interface ProductSource { fun fetch(code: String): Food }
interface CardCache {
    fun read(key: String): Food?
    fun save(key: String, food: Food)
}
interface Budget {
    fun <T : Any> load(source: String, key: String, cached: () -> T?, request: () -> T): T
}

class Lookup(private val source: ProductSource, private val cache: CardCache, private val budget: Budget) {
    fun card(code: String): Food {
        val key = "off:v1:card:" + Barcode.key(code)
        return budget.load("product", key, { cache.read(key) }) {
            val food = source.fetch(code)
            if (Barcode.key(food.code) != Barcode.key(code)) unavailable()
            cache.save(key, food)
            food
        }
    }
}
