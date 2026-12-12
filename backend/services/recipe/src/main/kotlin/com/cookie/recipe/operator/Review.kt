package com.cookie.recipe.operator

import com.cookie.recipe.*
import com.cookie.recipe.domain.*
import com.cookie.recipe.generated.operatorapi.api.ReviewApi
import com.cookie.recipe.generated.operatorapi.model.DraftPreview
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import java.util.UUID

data class ReviewedVariant(val variant: Variant, val original: Composition, val perServing: Composition)
data class Publication(val recipeId: UUID, val version: Long, val metadata: JsonNode,
                       val variants: List<ReviewedVariant>, val algorithm: Int = 1, val normalizedTitle: String = normalize(metadata.text("title")))

@RestController
@OperatorOnly
class Review(private val editors: Editors, private val drafts: Drafts) : ReviewApi {
    private val jdbc get() = editors.jdbc
    private val mapper get() = editors.mapper

    private fun profile(recipe: UUID, variantKey: String, key: String): JsonNode {
        val row = jdbc.queryForList("""SELECT b.frozen::text,i.id AS "ingredientId",p.id AS "profileId",i.name,i.state,i.base_unit AS unit,
            i.version AS "ingredientVersion",p.version AS "profileVersion",p.calories,p.protein_g AS "proteinG",
            p.fat_g AS "fatG",p.carbs_g AS "carbsG",p.fiber_g AS "fiberG"
            FROM draft_ingredient_bindings b JOIN ingredients i ON b.ingredient_id=i.id
            JOIN ingredient_profiles p ON b.profile_id=p.id
            WHERE b.recipe_id=? AND b.variant_key=? AND b.line_key=? AND b.confirmed
            AND (b.frozen IS NOT NULL OR (i.version=b.ingredient_version AND p.version=b.profile_version AND i.active AND p.active))""",
            recipe,variantKey,key).singleOrNull() ?: throw RecipeFailure("STALE_MAPPING",409)
        row["frozen"]?.let { return mapper.readTree(it as String) }
        val nutrients = nutrientNames.associateWith {
            (row[it] as? java.math.BigDecimal)?.toPlainString() ?: throw RecipeFailure("MISSING_NUTRIENT")
        }
        val allergens = jdbc.queryForList("SELECT allergen FROM ingredient_allergens WHERE ingredient_id=? ORDER BY allergen",
            String::class.java,row["ingredientId"])
        return mapper.node(row + mapOf("nutritionPer100" to nutrients, "allergens" to allergens))
    }

    private fun JsonNode.ordered(k: String) = rows(k).sortedBy { it.path("position").asInt() }.also { list ->
        require(list.map { it.text("key") }.distinct().size==list.size)
        require(list.map { it.path("position").asInt() }.distinct().size==list.size)
    }

    private fun variant(recipe: UUID, v: JsonNode): Variant {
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
            val p = profile(recipe,vk,key)
            val unit = l.path("input").text("unit")
            require(unit==p.text("unit") && (!l.has("prepared") || l.path("prepared").text("unit")==unit))
            require(!l.has("defaultEnabled") || (l.text("mode")=="OPTIONAL" && l.path("defaultEnabled").asBoolean()))
            Line(lineId(key),id("group",l.text("groupKey")),p.id("ingredientId"),p.id("profileId"),p.text("name"),p.text("state"),
                unit,l.path("input").text("value"),l.path("prepared").text("value").ifBlank { null },
                nutrientNames.associateWith { p.path("nutritionPer100").text(it) },p.rows("allergens").map { it.asString() },
                l.text("mode"),l.text("choiceKey").takeIf { it.isNotBlank() }?.let { id("choice",it) },
                l.get("quantityControl")?.let { mapper.treeToValue(it,Control::class.java) })
        }
        return Variant(id("variant",vk),v.text("label"),v.path("default").asBoolean(),
            mapper.treeToValue(v.path("yield"),Output::class.java),mapper.treeToValue(v.path("serving"),Output::class.java),
            groups,choices,lines,v.rows("rules").map { Rule(it.text("type"),lineId(it.text("left")),lineId(it.text("right"))) },
            v.ordered("steps").map { Step(it.text("text"),it.refs("requiresAll")) })
    }

    fun snapshot(key: String, expected: Long): Publication {
        val draft = drafts.draft(key)
        expect(draft["editVersion"] as Long,expected)
        require(draft["validationState"] in setOf("READY_FOR_REVIEW","REVIEWED"))
        val doc = draft["document"] as JsonNode
        require(doc.rows("variants").count { it.path("default").asBoolean() } == 1)
        require(doc.path("activeSeconds").asInt() in 0..doc.path("totalSeconds").asInt() && doc.rows("mealTypes").isNotEmpty())
        val recipe = draft["recipeId"] as UUID
        val version = (drafts.card(key)["current_version"] as? Long ?: 0L)+1
        return Publication(recipe,version,doc,doc.rows("variants").map {
            val variant = variant(recipe,it)
            val resolver = RecipeResolver(variant)
            val selection = Selection(recipe,version,variant.variantId)
            ReviewedVariant(variant,resolver.validate(selection),resolver.resolve(selection,1))
        })
    }

    override fun reviewRecipeDraft(editorialKey: String, idempotencyKey: UUID, ifMatch: String) =
        editors.run(idempotencyKey,expected=version(ifMatch)) { operator ->
            val publication = snapshot(editorialKey,version(ifMatch))
            val digest = mapper.digest(publication)
            jdbc.update("""UPDATE recipe_drafts SET review_digest=?,validation_state='REVIEWED',updated_by=?,updated_at=now()
                WHERE recipe_id=?""",digest,operator,publication.recipeId)
            jdbc.update("UPDATE recipes SET edit_version=edit_version+1 WHERE id=?",publication.recipeId)
            mapOf("recipeId" to publication.recipeId,"editorialKey" to editorialKey,"editVersion" to version(ifMatch)+1,
                "reviewDigest" to digest,"variants" to publication.variants)
        }

    override fun previewRecipeDraft(editorialKey: String, draftPreview: DraftPreview) = editors.run {
        val card = snapshot(editorialKey,drafts.card(editorialKey)["edit_version"] as Long)
        val selection = mapper.convertValue(draftPreview.selection,Selection::class.java)
        require(selection.recipeId==card.recipeId && selection.recipeVersion==card.version)
        val selected = card.variants.singleOrNull { it.variant.variantId==selection.variantId } ?: throw RecipeFailure("INVALID_SELECTION")
        mapper.document(RecipeResolver(selected.variant).resolve(selection,draftPreview.servings))
    }
}
