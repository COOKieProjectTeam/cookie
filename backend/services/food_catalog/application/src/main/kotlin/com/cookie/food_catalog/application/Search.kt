package com.cookie.food_catalog.application

import com.cookie.food_catalog.domain.*

fun interface SearchSource { fun fetch(query: SearchQuery): Results }
data class Results(val foods: List<Food>, val partial: Boolean)
data class Snapshot(val id: String, val key: String, val expires: Long, val results: Results)
data class Page(val items: List<Food>, val partial: Boolean, val next: String?)
interface SnapshotStore {
    fun key(text: String): String
    fun current(key: String): Snapshot?
    fun save(key: String, result: Results): Snapshot
    fun resume(key: String, cursor: String): Pair<Snapshot,Int>
    fun cursor(snapshot: Snapshot, offset: Int): String
}

class Search(private val source: SearchSource, private val store: SnapshotStore, private val budget: Budget) {
    fun page(raw: String, cursor: String?): Page {
        val query = SearchQuery(raw)
        val key = store.key(query.text)
        val (snapshot,offset) = if (cursor != null) store.resume(key,cursor) else
            budget.load("search",key,{ store.current(key) }) { store.save(key, source.fetch(query)) } to 0
        val results = snapshot.results
        return Page(results.foods.drop(offset).take(20), results.partial,
            if (snapshot.id.isNotEmpty() && offset + 20 < results.foods.size) store.cursor(snapshot,offset + 20) else null)
    }
}
