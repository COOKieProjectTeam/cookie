package com.cookie.recipe.persistence

import com.cookie.recipe.*
import com.cookie.recipe.application.EntitlementProvider
import com.cookie.recipe.domain.*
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
    fun key() = listOf(metric.toPlainString(),-matched.size,-extras.size,match,id,variant).joinToString(",")
}

@Component
@ConditionalOnProperty(name=["cookie.recipe.mode"],havingValue="api",matchIfMissing=true)
class Catalog(
    private val db: RecipeDatabase, val mapper: ObjectMapper, private val cursors: Cursors,
    private val entitlements: EntitlementProvider, private val clock: Clock,
) {
    private val jdbc get() = db.jdbc
    // Resolve externally before the transaction. Check expiry after waiting for local locks.
    fun rights(user: UUID): () -> Boolean {
        val grant = entitlements.resolve(user,clock.instant())
        return { grant.pro(clock.instant()) }
    }

    fun current(id: UUID, version: Long? = null): Publication {
        db.revision()
        val document = jdbc.queryForList("""SELECT v.document::text,v.snapshot_schema_version,
            EXISTS (SELECT FROM recipe_version_revocations q WHERE q.recipe_id=r.id AND q.version_number=v.version_number) revoked
            FROM recipes r JOIN recipe_versions v
            ON r.id=v.recipe_id AND v.version_number=r.current_version
            WHERE r.id=? AND r.status='PUBLISHED' AND v.document#>>'{metadata,catalogVisible}'='true'""",
            id).singleOrNull() ?: throw RecipeFailure("NOT_FOUND",404)
        if (document["revoked"] == true) throw RecipeFailure("RECIPE_REVOKED",409)
        val card = mapper.readValue(document["document"] as String, Publication::class.java)
        if (document["snapshot_schema_version"] != 1 || card.algorithm != 1)
            throw RecipeFailure("UNSUPPORTED_SNAPSHOT",500)
        if (version!=null && version!=card.version)
            throw RecipeFailure("RECIPE_VERSION_CONFLICT",409,mapOf("currentVersion" to card.version.toString()))
        return card
    }

    internal fun resolveForVerifiedPlan(batch: VerifiedBatch, selection: Selection): Publication {
        db.lockCatalog()
        val reservation=batch.reservation
        val constraints=batch.restrictions
        val row=jdbc.queryForList("""SELECT v.document::text,v.snapshot_schema_version,p.profile::text,p.ingredient_ids,
            EXISTS(SELECT FROM recipe_version_revocations q WHERE q.recipe_id=p.recipe_id
                AND q.version_number=p.version_number) AS revoked
            FROM recipe_planning_candidates p JOIN recipe_versions v USING(recipe_id,version_number)
            WHERE p.recipe_id=? AND p.version_number=? AND p.variant_id=? AND p.selection_digest=? AND p.review_digest=?
              AND p.algorithm=1 AND $freshPlanningConfiguration""",selection.recipeId,selection.recipeVersion,
            selection.variantId,reservation.selectionDigest,reservation.reviewDigest).singleOrNull()
            ?: throw RecipeFailure("PLANNING_UNAVAILABLE",409)
        if (row["revoked"]==true) throw RecipeFailure("RECIPE_REVOKED",409)
        val card=mapper.readValue(row["document"] as String,Publication::class.java)
        if (row["snapshot_schema_version"]!=1 || card.algorithm!=1) throw RecipeFailure("UNSUPPORTED_SNAPSHOT",500)
        val verified=card.planningProfiles(mapper).singleOrNull {
            it.reviewDigest==reservation.reviewDigest && it.selectionDigest==reservation.selectionDigest &&
                it.composition.selection==selection
        } ?: throw RecipeFailure("INVALID_SELECTION",409)
        val profile=verified.profile
        if (!profile.verifiedRestrictions.containsAll(constraints.restrictions) ||
            profile.confirmedAllergens.any(constraints.allergies::contains) ||
            verified.composition.lines.any { it.ingredientId in constraints.excludedIngredientIds })
            throw RecipeFailure("RESTRICTIONS_CHANGED",409)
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

    private fun purchase(composition: Composition): Document {
        val lines = composition.purchases(emptySet())
        val groups = lines.mapTo(mutableSetOf()) { it.groupId }
        return mapOf(
            "selection" to composition.selection, "requestedServings" to composition.requestedServings,
            "groups" to composition.groups.filter { it.groupId in groups },
            "lines" to lines.map { line ->
                mapOf("lineId" to line.lineId, "groupId" to line.groupId, "ingredientId" to line.ingredientId,
                    "name" to line.name, "state" to line.state, "input" to line.input)
            },
        )
    }

    fun details(user: UUID, card: Publication, pro: Boolean, variantId: UUID?, repeat: Composition? = null): Document {
        val policy = access(card,pro)
        val selected = card.variants.singleOrNull { if (variantId==null) it.variant.default else it.variant.variantId==variantId }
            ?: throw RecipeFailure("NOT_FOUND",404)
        if (policy==RecipeAccessPolicy.AUTHOR && !selected.variant.default) throw RecipeFailure("CUSTOMIZATION_LOCKED",403)
        val row = jdbc.queryForObject("""SELECT to_jsonb(i)::text FROM recipe_variant_index i
            WHERE recipe_id=? AND version_number=? AND variant_id=?""",String::class.java,card.recipeId,card.version,selected.variant.variantId)!!
        return buildMap {
            val candidate = Candidate(mapper.readTree(row),emptyList(),emptyList(),BigDecimal.ZERO,0)
            val summary = summary(user,candidate)
            if (repeat==null) put("summary",summary)
            else {
                // Repeat uses the immutable batch. A serving still needs independent per-line rounding.
                require(repeat.selection.variantId==selected.variant.variantId)
                val serving = resolve(card,pro,repeat.selection,1)
                put("summary",summary + mapOf("selection" to serving.selection, "allergens" to serving.allergens,
                    "nutritionPerServing" to serving.nutritionTotal))
            }
            put("purchase",purchase(repeat ?: selected.original))
            if (policy != RecipeAccessPolicy.SUMMARY) {
                put("yieldPrompt","NONE")
                put("composition",repeat ?: selected.original)
                for (field in listOf("equipment","storage","reheating")) card.metadata.get(field)?.let { put(field,it) }
            }
            if (policy==RecipeAccessPolicy.FULL) put("variants",card.variants.map { it.variant.copy(yieldPrompt="NONE") })
        }
    }

    fun preference(user: UUID, id: UUID) = jdbc.queryForList("SELECT preference FROM recipe_preferences WHERE account_id=? AND recipe_id=?",
        String::class.java,user,id).singleOrNull() ?: "NONE"

    private fun summary(user: UUID, candidate: Candidate): Document {
        val r = candidate.row
        val version = r.path("version_number").asLong()
        val fields = listOf("calories","protein_g","fat_g","carbs_g","fiber_g")
        return mapOf(
            "recipeId" to candidate.id,"recipeVersion" to version,"title" to r.text("title"),"type" to r.text("recipe_type"),
            "description" to r.text("description"),"mealTypes" to r.path("meal_types"),"difficulty" to r.text("difficulty"),
            "time" to mapOf("activeSeconds" to r.path("active_seconds"),"totalSeconds" to r.path("total_seconds")),
            "mealPrep" to r.path("meal_prep"),"cuisine" to r.text("cuisine"),"dietTags" to r.path("diet_tags"),
            "nutritionPerServing" to nutrientNames.zip(fields.map { r.text(it).toBigDecimal().setScale(3).toPlainString() }).toMap(),
            "allergens" to r.path("allergens"),"selection" to Selection(candidate.id,version,candidate.variant),
            "matchedIngredientIds" to candidate.matched,"availableExtraIngredientIds" to candidate.extras,
            "isDemo" to r.path("is_demo").asBoolean(), "preference" to (r.get("preference")?.asString() ?: preference(user,candidate.id)),
        )
    }

    fun list(user: UUID, f: Filters, cursor: String?): Document {
        val metrics = mapOf("CALORIES" to "calories","PROTEIN" to "protein_g","FAT" to "fat_g","CARBS" to "carbs_g")
        require(f.sort in listOf("RELEVANCE","TOTAL_TIME_ASC") || metrics.keys.any { f.sort==it+"_ASC" || f.sort==it+"_DESC" })
        require(f.term.length<=160 && f.limit in 1..100 && f.ingredients.distinct()==f.ingredients && f.ingredients.size<=20)
        require(f.type==null || f.type in setOf("STANDARD","BUILDER"))
        require((f.minutes ?: 0)>=0 && (f.min ?: BigDecimal.ZERO)>=BigDecimal.ZERO && (f.max==null || f.max>=(f.min ?: BigDecimal.ZERO)))
        val scope = "$user:catalog-v2:"+mapper.digest(f)
        val revision = db.revision() + if (f.favorite==null) "" else ":" + jdbc.queryForObject(
            "SELECT coalesce((SELECT preference_revision FROM recipe_account_state WHERE account_id=?),0)",Long::class.java,user)
        val after = cursors.after(cursor,scope,revision)?.split(',')
        val metric = when (f.sort) {
            "RELEVANCE" -> if (f.term.isEmpty() && f.ingredients.isEmpty()) "-extract(epoch FROM i.published_at)" else "0::numeric"
            "TOTAL_TIME_ASC" -> "i.total_seconds"
            else -> (if (f.sort.endsWith("_DESC")) "-" else "") + "i." + metrics.getValue(f.sort.substringBefore('_'))
        }
        // Only fixed column names and operators enter the SQL. All request values are bound.
        // Count actual and available matches separately, without changing the author selection.
        val rows = jdbc.queryForList("""
            WITH wanted AS (SELECT jsonb_array_elements_text(?::jsonb) AS id),
            scored AS (
                SELECT i.*, coalesce(p.preference,'NONE') AS preference,
                    ARRAY(SELECT id FROM wanted WHERE jsonb_exists(i.default_ingredient_ids,id) ORDER BY id) AS matched,
                    ARRAY(SELECT id FROM wanted WHERE i.recipe_type='BUILDER'
                        AND NOT jsonb_exists(i.default_ingredient_ids,id)
                        AND jsonb_exists(i.available_ingredient_ids,id) ORDER BY id) AS extras,
                    $metric AS metric,
                    CASE WHEN i.normalized_title=? THEN 0 WHEN starts_with(i.normalized_title,?) THEN 1 ELSE 2 END AS relevance
                FROM recipe_variant_index i JOIN recipes r ON i.recipe_id=r.id AND i.version_number=r.current_version
                LEFT JOIN recipe_preferences p ON p.account_id=? AND p.recipe_id=i.recipe_id
                WHERE NOT EXISTS (SELECT FROM recipe_version_revocations q WHERE q.recipe_id=r.id
                    AND q.version_number=i.version_number)
                    AND r.status='PUBLISHED' AND i.catalog_visible AND (i.recipe_type='STANDARD' OR i.is_default)
                    AND (?::boolean IS NULL OR ?=(coalesce(p.preference,'NONE')='FAVORITE'))
                    AND NOT EXISTS(SELECT FROM unnest(string_to_array(?,' ')) token WHERE strpos(i.normalized_title || ' ' || i.normalized_label,token)=0)
                    AND (?::text IS NULL OR jsonb_exists(i.meal_types,?)) AND i.diet_tags @> ?::jsonb
                    AND (?::text IS NULL OR i.cuisine=?) AND (?::text IS NULL OR i.recipe_type=?)
                    AND (?::bigint IS NULL OR i.total_seconds<=?)
                    AND (?::numeric IS NULL OR i.calories>=?) AND (?::numeric IS NULL OR i.calories<=?)
                    AND (?::boolean IS NULL OR i.meal_prep=?)
            ), best AS (
                SELECT DISTINCT ON (recipe_id) scored.*, -cardinality(matched) AS actual_rank,
                    -cardinality(extras) AS extra_rank
                FROM scored
                WHERE NOT EXISTS(SELECT FROM wanted) OR cardinality(matched)+cardinality(extras)>0
                ORDER BY recipe_id,metric,actual_rank,extra_rank,relevance,is_default DESC,variant_id
            )
            SELECT to_jsonb(best)::text FROM best
            WHERE ?::uuid IS NULL OR (metric,actual_rank,extra_rank,relevance,recipe_id,variant_id)
                > (?::numeric,?::int,?::int,?::int,?::uuid,?::uuid)
            ORDER BY metric,actual_rank,extra_rank,relevance,recipe_id,variant_id LIMIT ?
            """,String::class.java,mapper.writeValueAsString(f.ingredients),f.term,f.term,user,f.favorite,f.favorite,
            f.term,f.meal,f.meal,mapper.writeValueAsString(f.diets),f.cuisine,f.cuisine,f.type,f.type,
            f.minutes,f.minutes?.times(60L),f.min,f.min,f.max,f.max,f.mealPrep,f.mealPrep,
            after?.get(4),after?.get(0),after?.get(1),after?.get(2),after?.get(3),after?.get(4),after?.get(5),f.limit+1)
        val page = rows.take(f.limit).map { raw ->
            val row = mapper.readTree(requireNotNull(raw))
            fun ids(field: String) = row.rows(field).map { UUID.fromString(it.asString()) }
            Candidate(row,ids("matched"),ids("extras"),row.text("metric").toBigDecimal(),row.path("relevance").asInt())
        }
        return buildMap {
            put("items",page.map { summary(user,it) })
            if (rows.size>f.limit) put("nextCursor",cursors.issue(scope,revision,page.last().key()))
        }
    }
}
