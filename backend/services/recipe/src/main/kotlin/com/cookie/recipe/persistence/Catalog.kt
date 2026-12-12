package com.cookie.recipe.persistence

import com.cookie.recipe.*
import com.cookie.recipe.application.EntitlementProvider
import com.cookie.recipe.domain.*
import com.cookie.recipe.operator.Publication
import com.cookie.recipe.security.Cursors
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.math.BigDecimal
import java.time.Clock
import java.util.UUID

data class Filters(
    val term: String, val ingredients: List<UUID>, val meal: String?, val diets: List<String>,
    val cuisine: String?, val type: String?, val minutes: Int?, val min: BigDecimal?, val max: BigDecimal?,
    val mealPrep: Boolean?, val sort: String, val limit: Int, val favorite: Boolean? = null,
)

private data class Candidate(
    val row: JsonNode, val matched: List<UUID>, val extras: List<UUID>, val metric: BigDecimal, val match: Int,
) {
    val id = row.id("recipe_id")
    val variant = row.id("variant_id")
    fun key() = listOf(matched.size,extras.size,metric.toPlainString(),match,id,variant).joinToString(",")
}

@Component
@ConditionalOnProperty(name=["cookie.recipe.mode"],havingValue="api",matchIfMissing=true)
class Catalog(
    private val db: RecipeDatabase, val mapper: ObjectMapper, private val cursors: Cursors,
    private val entitlements: EntitlementProvider, private val clock: Clock,
) {
    private val jdbc get() = db.jdbc
    fun pro(user: UUID): Boolean {
        val at = clock.instant()
        return entitlements.resolve(user,at).pro(at)
    }

    fun current(id: UUID, version: Long? = null): Publication {
        db.revision()
        val document = jdbc.queryForList("""SELECT v.document::text FROM recipes r JOIN recipe_versions v
            ON r.id=v.recipe_id AND v.version_number=r.current_version
            WHERE r.id=? AND r.status='PUBLISHED' AND v.document#>>'{metadata,catalogVisible}'='true'""",
            String::class.java,id).singleOrNull() ?: throw RecipeFailure("NOT_FOUND",404)
        val card = mapper.readValue(document,Publication::class.java)
        if (version!=null && version!=card.version)
            throw RecipeFailure("RECIPE_VERSION_CONFLICT",409,mapOf("currentVersion" to card.version.toString()))
        return card
    }

    private fun access(card: Publication, pro: Boolean) = RecipeAccessPolicy.forCard(
        card.metadata.text("type"),card.metadata.path("isDemo").asBoolean(),pro)

    fun resolve(card: Publication, pro: Boolean, selection: Selection, servings: Int?): Composition {
        require(selection.recipeId==card.recipeId && selection.recipeVersion==card.version)
        if (servings!=null && servings !in 1..9999) throw RecipeFailure("INVALID_SERVINGS")
        val policy = access(card,pro)
        if (policy==RecipeAccessPolicy.SUMMARY) throw RecipeFailure("RECIPE_LOCKED",403)
        val variant = card.variants.singleOrNull { it.variant.variantId==selection.variantId }?.variant
            ?: throw RecipeFailure("INVALID_SELECTION")
        val result = RecipeResolver(variant).resolve(selection,servings ?: variant.base())
        if (!policy.allows(variant.default,result.selection)) throw RecipeFailure("CUSTOMIZATION_LOCKED",403)
        return result
    }

    fun details(user: UUID, card: Publication, pro: Boolean, variantId: UUID?): Document {
        val policy = access(card,pro)
        val selected = card.variants.singleOrNull { if (variantId==null) it.variant.default else it.variant.variantId==variantId }
            ?: throw RecipeFailure("NOT_FOUND",404)
        if (policy==RecipeAccessPolicy.AUTHOR && !selected.variant.default) throw RecipeFailure("CUSTOMIZATION_LOCKED",403)
        val row = jdbc.queryForObject("""SELECT to_jsonb(i)::text FROM recipe_variant_index i
            WHERE recipe_id=? AND version_number=? AND variant_id=?""",String::class.java,card.recipeId,card.version,selected.variant.variantId)!!
        return buildMap {
            put("summary",summary(user,Candidate(mapper.readTree(row),emptyList(),emptyList(),BigDecimal.ZERO,0),pro))
            if (policy != RecipeAccessPolicy.SUMMARY) {
                put("composition",selected.original)
                for (field in listOf("equipment","storage","reheating")) card.metadata.get(field)?.let { put(field,it) }
            }
            if (policy==RecipeAccessPolicy.FULL) put("variants",card.variants.map { it.variant })
        }
    }

    fun preference(user: UUID, id: UUID) = jdbc.queryForList("SELECT preference FROM recipe_preferences WHERE account_id=? AND recipe_id=?",
        String::class.java,user,id).singleOrNull() ?: "NONE"

    private fun summary(user: UUID, candidate: Candidate, pro: Boolean): Document {
        val r = candidate.row
        val version = r.path("version_number").asLong()
        val policy = RecipeAccessPolicy.forCard(r.text("recipe_type"),r.path("is_demo").asBoolean(),pro)
        val fields = listOf("calories","protein_g","fat_g","carbs_g","fiber_g")
        return mapOf(
            "recipeId" to candidate.id,"recipeVersion" to version,"title" to r.text("title"),"type" to r.text("recipe_type"),
            "description" to r.text("description"),"mealTypes" to r.path("meal_types"),"difficulty" to r.text("difficulty"),
            "time" to mapOf("activeSeconds" to r.path("active_seconds"),"totalSeconds" to r.path("total_seconds")),
            "mealPrep" to r.path("meal_prep"),"cuisine" to r.text("cuisine"),"dietTags" to r.path("diet_tags"),
            "nutritionPerServing" to nutrientNames.zip(fields.map { r.text(it).toBigDecimal().setScale(3).toPlainString() }).toMap(),
            "allergens" to r.path("allergens"),"selection" to Selection(candidate.id,version,candidate.variant),
            "matchedIngredientIds" to candidate.matched,"availableExtraIngredientIds" to candidate.extras,
            "capabilities" to policy.capabilities(), "preference" to preference(user,candidate.id),
        )
    }

    fun list(user: UUID, pro: Boolean, f: Filters, cursor: String?): Document {
        val metrics = mapOf("CALORIES" to "calories","PROTEIN" to "protein_g","FAT" to "fat_g","CARBS" to "carbs_g")
        require(f.sort in listOf("RELEVANCE","TOTAL_TIME_ASC") || metrics.keys.any { f.sort==it+"_ASC" || f.sort==it+"_DESC" })
        require(f.term.length<=160 && f.limit in 1..100 && f.ingredients.distinct()==f.ingredients && f.ingredients.size<=20)
        require(f.type==null || f.type in setOf("STANDARD","BUILDER"))
        require((f.minutes ?: 0)>=0 && (f.min ?: BigDecimal.ZERO)>=BigDecimal.ZERO && (f.max==null || f.max>=(f.min ?: BigDecimal.ZERO)))
        val scope = "$user:catalog:"+mapper.digest(f)
        val revision = db.revision() + if (f.favorite==null) "" else ":" + jdbc.queryForObject(
            "SELECT coalesce((SELECT preference_revision FROM recipe_account_state WHERE account_id=?),0)",Long::class.java,user)
        val after = cursors.after(cursor,scope,revision)
        val rows = jdbc.queryForList("""SELECT to_jsonb(i)::text FROM recipe_variant_index i JOIN recipes r
            ON i.recipe_id=r.id AND i.version_number=r.current_version
            WHERE r.status='PUBLISHED' AND i.catalog_visible AND (i.recipe_type='STANDARD' OR i.is_default)
            AND (?::boolean IS NULL OR ?=EXISTS(SELECT FROM recipe_preferences p WHERE p.account_id=?
                AND p.recipe_id=i.recipe_id AND preference='FAVORITE'))""",String::class.java,f.favorite,f.favorite,user)
        val candidates = rows.mapNotNull { json ->
            val r = mapper.readTree(requireNotNull(json))
            val title = r.text("normalized_title")
            val calories = r.text("calories").toBigDecimal()
            if (!f.term.split(' ').all(title::contains) ||
                f.meal!=null && r.rows("meal_types").none { it.asString()==f.meal } ||
                !r.rows("diet_tags").map { it.asString() }.containsAll(f.diets) ||
                f.cuisine!=null && r.text("cuisine")!=f.cuisine || f.type!=null && r.text("recipe_type")!=f.type ||
                f.minutes!=null && r.path("total_seconds").asLong()>f.minutes*60L ||
                f.min!=null && calories<f.min || f.max!=null && calories>f.max ||
                f.mealPrep!=null && r.path("meal_prep").asBoolean()!=f.mealPrep) return@mapNotNull null
            val matched = f.ingredients.filter { id -> r.rows("default_ingredient_ids").any { it.asString()==id.toString() } }
            val extras = if (r.text("recipe_type")!="BUILDER") emptyList() else (f.ingredients-matched.toSet())
                .filter { id -> r.rows("available_ingredient_ids").any { it.asString()==id.toString() } }
            if (f.ingredients.isNotEmpty() && matched.isEmpty() && extras.isEmpty()) return@mapNotNull null
            val metric = when (f.sort) {
                "RELEVANCE" -> BigDecimal.ZERO
                "TOTAL_TIME_ASC" -> r.text("total_seconds").toBigDecimal()
                else -> r.text(metrics.getValue(f.sort.substringBefore('_'))).toBigDecimal() *
                    (if (f.sort.endsWith("_DESC")) -1 else 1).toBigDecimal()
            }
            Candidate(r,matched,extras,metric,when { title==f.term -> 0; title.startsWith(f.term) -> 1; else -> 2 })
        }.sortedWith(compareByDescending<Candidate> { it.matched.size }.thenByDescending { it.extras.size }
            .thenBy { it.metric }.thenBy { it.match }.thenBy { it.id.toString() }.thenBy { it.variant.toString() })
            .distinctBy { it.id }
        val start = if (after==null) 0 else candidates.indexOfFirst { it.key()==after }.also { require(it>=0) }+1
        val page = candidates.drop(start).take(f.limit)
        return buildMap {
            put("items",page.map { summary(user,it,pro) })
            if (start+page.size<candidates.size) put("nextCursor",cursors.issue(scope,revision,page.last().key()))
        }
    }
}
