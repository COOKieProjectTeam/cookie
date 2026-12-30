package com.cookie.recipe.operator

import com.cookie.recipe.*
import com.cookie.recipe.domain.*
import com.cookie.recipe.persistence.*
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import java.util.UUID

internal class BoundVariants(private val editors: Editors) {
    private val jdbc get() = editors.jdbc
    private val mapper get() = editors.mapper

    private fun profiles(recipe: UUID): Map<Pair<String,String>, JsonNode> {
        val rows = jdbc.queryForList("""SELECT b.variant_key,b.line_key,b.frozen::text,
            i.id AS "ingredientId",p.id AS "profileId",i.name,i.state,i.base_unit AS unit,
            p.calories,p.protein_g AS "proteinG",p.fat_g AS "fatG",p.carbs_g AS "carbsG",p.fiber_g AS "fiberG",
            to_jsonb(ARRAY(SELECT allergen FROM ingredient_allergens a
                WHERE a.ingredient_id=i.id ORDER BY allergen))::text AS allergens
            FROM draft_ingredient_bindings b JOIN ingredients i ON b.ingredient_id=i.id
            JOIN ingredient_profiles p ON b.profile_id=p.id AND p.ingredient_id=i.id
            WHERE b.recipe_id=? AND b.confirmed
            AND (b.frozen IS NOT NULL OR (i.version=b.ingredient_version AND p.version=b.profile_version AND i.active AND p.active))""",recipe)
        return rows.associate { row ->
            val key = row["variant_key"] as String to (row["line_key"] as String)
            val snapshot = (row["frozen"] as? String)?.let { mapper.readTree(it) } ?: run {
                val nutrients = nutrientNames.associateWith {
                    (row[it] as? java.math.BigDecimal)?.toPlainString() ?: throw RecipeFailure("MISSING_NUTRIENT")
                }
                mapper.node(row + mapOf("nutritionPer100" to nutrients, "allergens" to mapper.readTree(row["allergens"] as String)))
            }
            key to snapshot
        }
    }

    private fun JsonNode.ordered(k: String) = rows(k).sortedBy { it.path("position").asInt() }.also { list ->
        require(list.map { it.text("key") }.distinct().size==list.size)
        require(list.map { it.path("position").asInt() }.distinct().size==list.size)
    }

    private fun variant(recipe: UUID, v: JsonNode, profiles: Map<Pair<String,String>, JsonNode>): Variant {
        val vk = v.text("key")
        fun id(kind: String,key: String) = UUID.nameUUIDFromBytes("$recipe/$vk/$kind/$key".toByteArray())
        fun lineId(key: String) = id("line",key)
        fun JsonNode.refs(k: String) = rows(k).map { lineId(it.asString()) }
        val groups = v.ordered("groups").map { Group(id("group",it.text("key")),it.text("label")) }
        val choices = v.rows("choices").map {
            Choice(id("choice",it.text("key")),it.text("label"),it.path("min").asInt(),it.path("max").asInt(),it.refs("defaultLineKeys"))
        }
        val lines = v.ordered("lines").map { l ->
            val key = l.text("key")
            val p = profiles[vk to key] ?: throw RecipeFailure("STALE_MAPPING",409)
            val unit = l.path("input").text("unit")
            require(unit==p.text("unit") && (!l.has("prepared") || l.path("prepared").text("unit")==unit))
            Line(lineId(key),id("group",l.text("groupKey")),p.id("ingredientId"),p.id("profileId"),p.text("name"),p.text("state"),
                unit,l.path("input").text("value"),l.path("prepared").text("value").ifBlank { null },
                nutrientNames.associateWith { p.path("nutritionPer100").text(it) },p.rows("allergens").map { it.asString() },
                l.text("mode"),l.text("choiceKey").takeIf { it.isNotBlank() }?.let { id("choice",it) },
                l.get("quantityControl")?.let { mapper.treeToValue(it,Control::class.java) })
        }
        return Variant(id("variant",vk),v.text("label"),v.path("default").asBoolean(),
            mapper.treeToValue(v.path("yield"),Output::class.java),mapper.treeToValue(v.path("serving"),Output::class.java),
            groups,choices,lines,v.rows("rules").map { Rule(it.text("type"),lineId(it.text("left")),lineId(it.text("right"))) },
            v.ordered("steps").map { Step(it.text("text"),it.refs("requiresAll")) },
            v.text("yieldPrompt").ifBlank { "NONE" },
            v.get("portionPolicy")?.let { mapper.treeToValue(it, PortionPolicy::class.java) })
    }

    fun load(recipe: UUID, document: JsonNode): List<Variant> {
        val profiles = profiles(recipe)
        return document.rows("variants").map { variant(recipe,it,profiles) }
    }
}

@Component
@OperatorOnly
class SnapshotFactory(private val editors: Editors, private val drafts: DraftStore) {
    fun snapshot(key: String, expected: Long): Publication {
        val draft = drafts.draft(key)
        expect(draft["editVersion"] as Long,expected)
        require(draft["validationState"] in setOf("READY_FOR_REVIEW","REVIEWED"))
        val doc = drafts.validatedDocument(draft)
        require(doc.rows("variants").count { it.path("default").asBoolean() } == 1)
        require(doc.path("activeSeconds").asInt() in 0..doc.path("totalSeconds").asInt() && doc.rows("mealTypes").isNotEmpty())
        require(doc.rows("dietTags").all { tag ->
            com.cookie.recipe.generated.model.RecipeDietType.entries.any { it.value == tag.asString() }
        })
        val recipe = draft["recipeId"] as UUID
        // Restoring an old publication freezes its lines. A new review for planning needs live bindings.
        if (doc.rows("planningProfiles").isNotEmpty() && editors.jdbc.queryForObject(
                "SELECT EXISTS(SELECT FROM draft_ingredient_bindings WHERE recipe_id=? AND frozen IS NOT NULL)",
                Boolean::class.java, recipe) == true) throw RecipeFailure("STALE_MAPPING",409)
        val version = (drafts.card(key)["current_version"] as? Long ?: 0L)+1
        return Publication(recipe,version,doc,BoundVariants(editors).load(recipe,doc).map { variant ->
            val resolver = RecipeResolver(variant)
            val selection = Selection(recipe,version,variant.variantId)
            val original = resolver.validate(selection)
            ReviewedVariant(variant,original,ServingTotals(resolver.resolve(selection,1).nutritionTotal),resolver.availableExtras(original))
        })
    }

}
