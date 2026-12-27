package com.cookie.recipe.persistence

import com.cookie.recipe.*
import com.cookie.recipe.domain.*
import com.cookie.recipe.generated.internalapi.model.RecipeBatchQuery
import com.cookie.recipe.generated.internalapi.model.RecipeCandidateQuery
import com.cookie.recipe.generated.internalapi.model.RecipePlanningScope
import com.cookie.recipe.security.Cursors
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.util.UUID

// Dictionary writes bump ingredients.version for all profile, state and allergen changes.
internal const val freshPlanningConfiguration = """NOT EXISTS (SELECT FROM unnest(p.ingredient_ids) AS used(id)
        LEFT JOIN ingredients ing ON ing.id=used.id
        WHERE ing.active IS NOT TRUE OR (p.compact->'ingredientVersions'->>used.id::text)::bigint IS DISTINCT FROM ing.version)"""

@Component
@ConditionalOnProperty(name=["cookie.recipe.mode"], havingValue="api", matchIfMissing=true)
class RecipePlanningQueries(
    private val db: RecipeDatabase, private val mapper: ObjectMapper, private val cursors: Cursors,
) {
    private val jdbc get() = db.jdbc

    /** Caller holds the account and catalog locks through both revision and data reads. */
    private fun revision(scope: RecipePlanningScope): String {
        val catalog = db.revision()
        val preference = jdbc.queryForObject("""SELECT coalesce((SELECT preference_revision
            FROM recipe_account_state WHERE account_id=?),0)""", Long::class.java, scope.accountId)
        return mapper.digest(listOf("planning-v1", scope, catalog, preference))
    }

    private fun stale(): Nothing = throw RecipeFailure("CANDIDATE_SET_STALE",409)

    fun candidates(input: RecipeCandidateQuery, scheduled: Boolean): Document {
        require(input.mealTypes.size in 1..4 && input.restrictions.size <= 5 && input.allergies.size <= 14 &&
            input.excludedIngredientIds.size <= 512 && (!scheduled || input.explicitRecipeId == null))
        require(input.allergies.all { code -> com.cookie.recipe.generated.model.RecipeAllergen.entries.any { it.value == code } })
        require(input.restrictions.all { it in setOf("VEGAN","VEGETARIAN","PESCATARIAN","GLUTEN_FREE","LACTOSE_FREE") })
        require(input.mealTypes.all { it in setOf("BREAKFAST","LUNCH","DINNER","SNACK") })
        val manual = input.alternativeScope != null
        require(input.alternativeScope?.let { !scheduled && it.isNotBlank() && it.length <= 256 } != false)
        val title = input.titleContains.orEmpty()
        require(title.length <= 160 && '\u0000' !in title)
        val limit = if (manual) 15 else 50
        val revision = revision(input.scope)
        val scope = mapper.digest(listOf("planning-v1", scheduled, input.copy(cursor=null)))
        val after = try {
            cursors.after(input.cursor, scope, revision)?.split(':', limit=2)
        } catch (e: RecipeFailure) {
            if (e.code == "CURSOR_STALE") stale()
            throw e
        }
        val empty = jdbc.queryForObject("""SELECT NOT EXISTS(SELECT FROM recipes r
            JOIN recipe_variant_index i ON i.recipe_id=r.id AND i.version_number=r.current_version
            WHERE r.status='PUBLISHED' AND i.catalog_visible AND NOT EXISTS(SELECT FROM recipe_version_revocations q
                WHERE q.recipe_id=r.id AND q.version_number=r.current_version))""", Boolean::class.java) == true
        val rows = jdbc.queryForList("""SELECT p.recipe_id,p.preset_key,p.selection_digest,p.review_digest,
            p.profile::text,p.canonical_selection::text,(p.compact-'ingredientVersions')::text AS compact,to_json(p.ingredient_ids)::text AS ids,
            coalesce(pref.preference,'NONE') AS preference,p.algorithm
            FROM recipe_planning_candidates p JOIN recipes r ON r.id=p.recipe_id AND r.current_version=p.version_number
            JOIN recipe_variant_index i USING (recipe_id,version_number,variant_id)
            LEFT JOIN recipe_preferences pref ON pref.recipe_id=p.recipe_id AND pref.account_id=?
            WHERE r.status='PUBLISHED' AND i.catalog_visible AND $freshPlanningConfiguration
                AND NOT EXISTS(SELECT FROM recipe_version_revocations q WHERE q.recipe_id=p.recipe_id AND q.version_number=p.version_number)
                AND strpos(i.normalized_title,?) > 0
                AND (?::uuid IS NULL OR p.recipe_id=?)
                AND (?::uuid IS NULL OR (p.recipe_id,p.preset_key) > (?,?))
            ORDER BY p.recipe_id,p.preset_key LIMIT 101""", input.scope.accountId, normalize(title),
            input.explicitRecipeId, input.explicitRecipeId, after?.first()?.let(UUID::fromString),
            after?.first()?.let(UUID::fromString), after?.last())
        val items = mutableListOf<Document>()
        val excluded = input.excludedIngredientIds.toSet()
        var bytes = 4096 // Envelope, revision and the bounded cursor.
        var last: String? = null
        var more = false
        for ((index, row) in rows.withIndex()) {
            if (index == 100 || items.size == limit) { more = true; break }
            val profile = mapper.readValue(row["profile"] as String, PlanningProfile::class.java)
            val ids = mapper.readTree(row["ids"] as String).toList().map { UUID.fromString(it.asString()) }
            if (profile.allergensReviewed && profile.distributionPolicy.reviewed && row["algorithm"] == 1 &&
                profile.eligibleMealTypes.any(input.mealTypes::contains) &&
                profile.verifiedRestrictions.containsAll(input.restrictions) &&
                profile.confirmedAllergens.none(input.allergies::contains) && ids.none(excluded::contains) &&
                (manual || input.explicitRecipeId != null || row["preference"] != "DO_NOT_RECOMMEND")) {
                val candidate = mapper.document(mapper.readTree(row["compact"] as String)) + mapOf(
                    "selection" to mapper.readTree(row["canonical_selection"] as String),
                    "selectionDigest" to row.getValue("selection_digest")!!, "reviewDigest" to row.getValue("review_digest")!!,
                    "preference" to row.getValue("preference")!!, "algorithm" to 1, "profile" to profile, "ingredientIds" to ids)
                val size = mapper.writeValueAsBytes(candidate).size + 1
                if (size + bytes > 524288) {
                    if (items.isEmpty()) throw RecipeFailure("SNAPSHOT_TOO_LARGE",500)
                    more = true
                    break // Do not advance past the first candidate which did not fit.
                }
                items.add(candidate)
                bytes += size
            }
            last = row["recipe_id"].toString() + ":" + row["preset_key"]
        }
        return buildMap {
            put("revision",revision)
            put("catalogEmpty",empty)
            put("items",items)
            if (more) put("nextCursor",cursors.issue(scope,revision,requireNotNull(last)))
        }
    }

    /** Check stored editorial approvals without exposing historical recipes or relying on current visibility. */
    fun pins(input: com.cookie.recipe.generated.internalapi.model.RecipePinQuery): Document {
        require(input.cooks.size in 1..10 && input.cooks.all { it.requestedServings in 1..9999 && it.recipeVersion>0 })
        val rows=input.cooks.joinToString(",") { "(?::uuid,?::bigint,?::text,?::text)" }
        val checked=jdbc.query("""SELECT x.digest,x.review,x.id,x.version FROM (VALUES $rows) AS x(id,version,digest,review)
            JOIN recipe_planning_candidates p ON p.recipe_id=x.id AND p.version_number=x.version
                AND p.selection_digest=x.digest AND p.review_digest=x.review
            JOIN recipe_versions v USING(recipe_id,version_number)
            WHERE p.algorithm=1 AND v.snapshot_schema_version=1 AND $freshPlanningConfiguration
                AND NOT EXISTS(SELECT FROM recipe_version_revocations q WHERE q.recipe_id=x.id AND q.version_number=x.version)""",
            { rs,_ -> listOf(rs.getString(1),rs.getString(2),rs.getObject(3,UUID::class.java),rs.getLong(4)) },
            *input.cooks.flatMap { listOf<Any>(it.recipeId,it.recipeVersion,it.selectionDigest,it.reviewDigest) }.toTypedArray()).toSet()
        return mapOf("revision" to revision(input.scope),"allowed" to input.cooks.map {
            listOf(it.selectionDigest,it.reviewDigest,it.recipeId,it.recipeVersion) in checked
        })
    }

    fun resolve(input: RecipeBatchQuery, scheduled: Boolean): Document {
        require(input.cooks.size in 1..10 && input.cooks.all { it.requestedServings in 1..9999 && it.recipeVersion > 0 })
        if (input.revision != revision(input.scope)) stale()
        val ids = input.cooks.map { it.recipeId }.distinct().joinToString(",", "{", "}")
        val eligible = jdbc.query("""SELECT p.recipe_id,p.version_number,p.selection_digest
            FROM recipe_planning_candidates p JOIN recipes r ON r.id=p.recipe_id AND r.current_version=p.version_number
            JOIN recipe_variant_index i USING (recipe_id,version_number,variant_id)
            WHERE p.recipe_id=ANY(?::uuid[]) AND i.catalog_visible AND $freshPlanningConfiguration""",
            { row, _ -> Triple(row.getObject(1,UUID::class.java),row.getLong(2),row.getString(3)) },ids).toSet()
        val cards = jdbc.query("""SELECT v.recipe_id,v.document::text,v.snapshot_schema_version,
            coalesce(p.preference,'NONE') FROM recipe_versions v JOIN recipes r
            ON r.id=v.recipe_id AND r.current_version=v.version_number
            LEFT JOIN recipe_preferences p ON p.recipe_id=v.recipe_id AND p.account_id=?
            WHERE v.recipe_id=ANY(?::uuid[]) AND r.status='PUBLISHED' AND v.document#>>'{metadata,catalogVisible}'='true'
            AND NOT EXISTS(SELECT FROM recipe_version_revocations q WHERE q.recipe_id=r.id AND q.version_number=v.version_number)
            """, { row, _ ->
            val card = if (row.getInt(3)==1 && (!scheduled || row.getString(4)!="DO_NOT_RECOMMEND"))
                mapper.readValue(row.getString(2),Publication::class.java).takeIf { it.algorithm == 1 } else null
            row.getObject(1,UUID::class.java) to card
        },input.scope.accountId,ids).toMap()
        val profiles = cards.mapValues { (_, card) -> card?.planningProfiles(mapper)?.associateBy { it.selectionDigest } }
        val items = input.cooks.map { cook ->
            val entry = profiles[cook.recipeId]?.get(cook.selectionDigest)
            val card = cards[cook.recipeId]
            val id = mapOf("selectionDigest" to cook.selectionDigest)
            if (Triple(cook.recipeId, cook.recipeVersion, cook.selectionDigest) !in eligible ||
                card == null || entry == null || entry.reviewDigest != cook.reviewDigest || card.version != cook.recipeVersion) {
                id + mapOf("errorCode" to "RECIPE_NOT_ELIGIBLE")
            } else {
                val selection = entry.composition.selection
                val variant = card.variants.single { it.variant.variantId == selection.variantId }.variant
                val result = RecipeResolver(variant).resolve(selection,cook.requestedServings)
                id + mapOf("composition" to result, "allocations" to result.allocationNutrition())
            }
        }
        return mapOf("revision" to input.revision, "items" to items)
    }
}
