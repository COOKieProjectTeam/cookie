package com.cookie.food_catalog.domain

import java.text.Normalizer

private val token = Regex("""\p{L}+|\d+(?:\.\d+)?(?:%|мл|кг|г|л)?""")
private fun words(raw: String) = token.findAll(Normalizer.normalize(raw, Normalizer.Form.NFKC)
    .lowercase().replace('ё','е').replace(Regex("""(?<=\d),(?=\d)"""), ".")
    .replace(Regex("""(?<=\d)\s+(?=%|(?:мл|кг|г|л)\b)"""), ""))
    .map { it.value }.toList()

class SearchQuery(raw: String) {
    init {
        if (raw.codePointCount(0, raw.length) !in 1..120) throw CatalogFailure("INVALID_INPUT",400)
    }
    val tokens = words(raw)
    val text = tokens.joinToString(" ")
    init {
        if (text.length !in 1..120 || tokens.size !in 1..12) throw CatalogFailure("INVALID_INPUT",400)
    }

    /** Only quoted Unicode words and decimal quantities may originate in the input. */
    fun expression(): String {
        fun phrase(parts: List<String>) = parts.joinToString(" ") { "\"$it\"" }
        var result = "(" + phrase(tokens) + ")"
        val groups = (1..minOf(3, tokens.size - 1)).flatMap { size ->
            (0..tokens.size-size).map { start -> start until start+size }
        }.sortedBy { if (it.first == 0 || it.last == tokens.lastIndex) 0 else 1 }
        fun append(clause: String) {
            val proposal = "$result OR ($clause)"
            if (proposal.toByteArray().size <= 2048) result = proposal
        }
        for (range in groups.filter { r -> r.all { tokens[it].first().isLetter() } }.take(6)) {
            val brand = tokens.slice(range)
            val variants = listOf(brand.joinToString(" ") { it.replaceFirstChar(Char::uppercase) },
                brand.joinToString(" "), brand.joinToString(" ").uppercase()).distinct()
            val others = tokens.filterIndexed { i,_ -> i !in range }
            val field = variants.joinToString(" OR ") { "brands:\"xx:$it\"" }
            append("(${phrase(others)}) AND ($field)")
        }
        val longest = tokens.indices.filter { tokens[it].first().isLetter() && tokens[it].length >= 5 }
            .maxByOrNull { tokens[it].length }
        if (longest != null && tokens.count { it.first().isLetter() } >= 2)
            append(phrase(tokens.filterIndexed { i,_ -> i != longest }))
        return result
    }

    fun rank(candidates: List<Food>): List<Food> {
        return candidates.take(100).mapIndexed { index, food -> score(food, index) }
            .sortedWith(compareByDescending<Score> { it.points }.thenByDescending { it.matched }
                .thenByDescending { it.exact }.thenBy { it.distance }.thenByDescending { it.food.russian }
                .thenByDescending { it.complete }.thenBy { it.position })
            .map { it.food }.distinctBy { Barcode.key(it.code) }
    }

    private data class Score(val food: Food, val points: Int, val matched: Int, val exact: Int,
        val distance: Int, val complete: Int, val position: Int)

    private fun score(food: Food, index: Int): Score {
        val name = words(food.name)
        val brand = (food.brands + listOfNotNull(food.brand)).flatMap(::words)
        val all = (name + brand).distinct()
        val deltas = tokens.map { term -> all.minOfOrNull { distance(term,it) } ?: 99 }
        val matched = deltas.count { it < 99 }
        // Interpret brand tokens only for this candidate. Always keep a product word.
        val letters = tokens.filter { it.first().isLetter() }
        val brands = letters.intersect(brand.toSet()).takeIf { matchedBrand ->
            letters.any { it !in matchedBrand } && !letters.all(name::contains)
        }.orEmpty()
        val product = letters.filterNot(brands::contains)
        val inName = product.count { term -> name.any { distance(term,it) < 99 } }
        val numeric = tokens.filter { it.first().isDigit() }
        val quantities = name.filter { it.first().isDigit() }
        val conflicting = numeric.any { n -> quantities.any { unit(it) == unit(n) } && quantities.none { distance(n,it) == 0 } }
        val accessory = tokens.size == 1 && name.size > 1 &&
            name.any { it.startsWith("соус") || it.startsWith("салат") || it.startsWith("пицц") || it.startsWith("суп") } &&
            tokens.first().let { it !in setOf("соус","салат","пицца","суп") }
        val complete = with(food.nutrients) { listOf(protein,fat,availableCarbs(),fiber).count { it != null } }
        val modifiers = product.drop(1) + numeric
        val confirmed = modifiers.count { m -> name.any { distance(m,it) < 99 } }
        val score = 40 * matched / tokens.size + 25 * inName / product.size.coerceAtLeast(1) +
            (if (brands.isNotEmpty() || letters.isNotEmpty() && letters.all(name::contains)) 15 else 0) +
            15 * confirmed / modifiers.size.coerceAtLeast(1) + (if (food.russian) 3 else 0) + complete / 2 -
            (if (conflicting || accessory || (product.isNotEmpty() && inName == 0)) 100 else 0)
        return Score(food,score,matched,deltas.count { it == 0 },deltas.sum(),complete,index)
    }
}

private fun unit(s: String) = s.dropWhile { it.isDigit() || it == '.' }
private fun distance(a: String, b: String): Int {
    if (a == b) return 0
    if (a.first().isDigit() || b.first().isDigit()) {
        val u = unit(a)
        return if (u == unit(b) && a.removeSuffix(u).toBigDecimalOrNull()
            ?.compareTo(b.removeSuffix(u).toBigDecimalOrNull() ?: return 99) == 0) 0 else 99
    }
    val max = if (a.length >= 9) 2 else if (a.length >= 5) 1 else 0
    if (max == 0 || kotlin.math.abs(a.length - b.length) > max) return 99
    val d = Array(a.length + 1) { IntArray(b.length + 1) }
    for (i in 0..a.length) d[i][0] = i
    for (j in 0..b.length) d[0][j] = j
    for (i in 1..a.length) for (j in 1..b.length) {
        d[i][j] = minOf(d[i-1][j]+1, d[i][j-1]+1, d[i-1][j-1] + if (a[i-1] == b[j-1]) 0 else 1)
        if (i > 1 && j > 1 && a[i-1] == b[j-2] && a[i-2] == b[j-1])
            d[i][j] = minOf(d[i][j],d[i-2][j-2]+1)
    }
    return d[a.length][b.length].takeIf { it <= max } ?: 99
}
