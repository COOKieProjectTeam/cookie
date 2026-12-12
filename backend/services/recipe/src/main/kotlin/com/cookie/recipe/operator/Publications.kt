package com.cookie.recipe.operator

import com.cookie.recipe.*
import com.cookie.recipe.generated.operatorapi.api.PublishApi
import com.cookie.recipe.generated.operatorapi.api.ArchiveApi
import com.cookie.recipe.generated.operatorapi.model.PublishGroup
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@OperatorOnly
class Publications(private val editors: Editors, private val drafts: Drafts, private val review: Review) : PublishApi, ArchiveApi {
    private val jdbc get() = editors.jdbc
    private val mapper get() = editors.mapper

    private fun invalidateCatalog() {
        jdbc.update("UPDATE catalog_state SET revision=revision+1,updated_at=now()")
    }

    override fun publishRecipeDrafts(idempotencyKey: UUID, publishGroup: PublishGroup) =
        editors.run(idempotencyKey,publishGroup,created=true) { operator ->
            val items = publishGroup.items.sortedBy { it.editorialKey }
            require(items.size in 1..100 && items.map { it.editorialKey }.distinct().size==items.size)
            val results = items.map {
                val key = it.editorialKey
                val snapshot = review.snapshot(key,it.editVersion)
                val hash = mapper.digest(snapshot)
                if (drafts.draft(key)["reviewDigest"]!=hash || hash!=it.reviewDigest) throw RecipeFailure("REVIEW_REQUIRED",409)
                val default = snapshot.variants.single { v -> v.variant.default }.variant.variantId
                jdbc.update("""INSERT INTO recipe_versions(recipe_id,version_number,snapshot_schema_version,document,
                    document_hash,default_variant_id,published_by) VALUES(?,?,1,?::jsonb,?,?,?)""",
                    snapshot.recipeId,snapshot.version,mapper.writeValueAsString(snapshot),hash,default,operator)
                jdbc.update("""UPDATE recipes SET current_version=?,status='PUBLISHED',archived_at=NULL,
                    edit_version=edit_version+1,updated_at=now() WHERE id=?""",snapshot.version,snapshot.recipeId)
                jdbc.update("DELETE FROM recipe_drafts WHERE recipe_id=?",snapshot.recipeId)
                mapOf("recipeId" to snapshot.recipeId,"recipeVersion" to snapshot.version,"editVersion" to it.editVersion+1)
            }
            invalidateCatalog()
            mapOf("items" to results)
        }

    override fun listRecipeVersions(editorialKey: String, cursor: String?) = editors.run {
        editors.page(jdbc.queryForList("""SELECT version_number,published_at,document_hash FROM recipe_versions
            WHERE recipe_id=? ORDER BY version_number DESC""",drafts.card(editorialKey)["id"]).map { mapper.document(it) },cursor)
    }

    private fun read(key: String, number: Long): Publication {
        val json = jdbc.queryForList("SELECT document::text FROM recipe_versions WHERE recipe_id=? AND version_number=?",
            String::class.java,drafts.card(key)["id"],number).singleOrNull() ?: throw RecipeFailure("NOT_FOUND",404)
        return mapper.readValue(json,Publication::class.java)
    }

    override fun getRecipeVersion(editorialKey: String, version: Long) = editors.run {
        mapper.document(read(editorialKey,version))
    }

    override fun archiveRecipe(editorialKey: String, idempotencyKey: UUID, ifMatch: String) =
        editors.run(idempotencyKey,expected=version(ifMatch)) {
            val card = drafts.card(editorialKey)
            expect(card["edit_version"] as Long,version(ifMatch))
            if (card["status"]!="PUBLISHED") throw RecipeFailure("INVALID_STATUS",409)
            val id = card["id"] as UUID
            jdbc.update("UPDATE recipes SET status='ARCHIVED',edit_version=edit_version+1,archived_at=now() WHERE id=?",id)
            invalidateCatalog()
            mapOf("recipeId" to id,"editVersion" to version(ifMatch)+1,"status" to "ARCHIVED")
        }

    override fun restoreRecipeDraft(editorialKey: String, version: Long, idempotencyKey: UUID, ifMatch: String) =
        editors.run(idempotencyKey,version,com.cookie.recipe.operator.version(ifMatch),true) { operator ->
            val source = read(editorialKey,version)
            val id = drafts.save(drafts.batch(operator),operator,source.metadata,com.cookie.recipe.operator.version(ifMatch),true)
            source.metadata.rows("variants").zip(source.variants).forEach { (variant,reviewed) ->
                variant.rows("lines").sortedBy { it.path("position").asInt() }.zip(reviewed.variant.lines).forEach { (raw,line) ->
                    jdbc.update("""UPDATE draft_ingredient_bindings SET confirmed=true,binding_mode='RESTORED',
                        ingredient_id=?,profile_id=?,frozen=?::jsonb WHERE recipe_id=? AND variant_key=? AND line_key=?""",
                        line.ingredientId,line.profileId,mapper.writeValueAsString(line),id,variant.text("key"),raw.text("key"))
                }
            }
            jdbc.update("UPDATE recipe_drafts SET based_on_version=?,validation_state='READY_FOR_REVIEW' WHERE recipe_id=?",version,id)
            drafts.draft(editorialKey)
        }
}
