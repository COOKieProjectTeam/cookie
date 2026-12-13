package com.cookie.recipe.operator

import com.cookie.recipe.*
import com.cookie.recipe.generated.operatorapi.api.PublishApi
import com.cookie.recipe.generated.operatorapi.api.ArchiveApi
import com.cookie.recipe.generated.operatorapi.model.PublishGroup
import org.springframework.web.bind.annotation.RestController
import com.cookie.recipe.persistence.Publication
import com.cookie.recipe.persistence.projectPlanning
import java.util.UUID

@RestController
@OperatorOnly
class Publications(private val editors: Editors, private val drafts: DraftStore, private val factory: SnapshotFactory) : PublishApi, ArchiveApi {
    private val jdbc get() = editors.jdbc
    private val mapper get() = editors.mapper

    override fun publishRecipeDrafts(idempotencyKey: UUID, publishGroup: PublishGroup) =
        editors.run(idempotencyKey,publishGroup,created=true) { operator ->
            val items = publishGroup.items.sortedBy { it.editorialKey }
            require(items.size in 1..100 && items.map { it.editorialKey }.distinct().size==items.size)
            val results = items.map {
                val key = it.editorialKey
                val snapshot = factory.snapshot(key,it.editVersion)
                val hash = mapper.digest(snapshot)
                if (drafts.draft(key)["reviewDigest"]!=hash || hash!=it.reviewDigest) throw RecipeFailure("REVIEW_REQUIRED",409)
                val default = snapshot.variants.single { v -> v.variant.default }.variant.variantId
                jdbc.update("""INSERT INTO recipe_versions(recipe_id,version_number,snapshot_schema_version,document,
                    document_hash,default_variant_id,published_by) VALUES(?,?,1,?::jsonb,?,?,?)""",
                    snapshot.recipeId,snapshot.version,mapper.writeValueAsString(snapshot),hash,default,operator)
                jdbc.update("""UPDATE recipes SET current_version=?,status='PUBLISHED',archived_at=NULL,
                    edit_version=edit_version+1,updated_at=now() WHERE id=?""",snapshot.version,snapshot.recipeId)
                snapshot.projectPlanning(mapper, jdbc)
                drafts.removeDraft(snapshot.recipeId,operator)
                editors.audit(operator,"publication",snapshot.recipeId,snapshot.version-1,snapshot.version,hash)
                mapOf("recipeId" to snapshot.recipeId,"recipeVersion" to snapshot.version,"editVersion" to it.editVersion+1)
            }
            editors.invalidateCatalog()
            mapOf("items" to results)
        }

    override fun listRecipeVersions(editorialKey: String, cursor: String?) = editors.run {
        editors.page(cursor) { limit,offset ->
            jdbc.queryForList("""SELECT version_number,published_at,document_hash FROM recipe_versions
            WHERE recipe_id=? ORDER BY version_number DESC LIMIT ? OFFSET ?""",drafts.card(editorialKey)["id"],limit,offset).map { mapper.document(it) }
        }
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
        editors.run(idempotencyKey,expected=version(ifMatch)) { operator ->
            val card = drafts.card(editorialKey)
            expect(card["edit_version"] as Long,version(ifMatch))
            if (card["status"]!="PUBLISHED") throw RecipeFailure("INVALID_STATUS",409)
            val id = card["id"] as UUID
            jdbc.update("UPDATE recipes SET status='ARCHIVED',edit_version=edit_version+1,archived_at=now() WHERE id=?",id)
            drafts.touchReport(operator,id)
            editors.invalidateCatalog()
            mapOf("recipeId" to id,"editVersion" to version(ifMatch)+1,"status" to "ARCHIVED")
        }

    override fun restoreRecipeDraft(editorialKey: String, version: Long, idempotencyKey: UUID, ifMatch: String) =
        editors.run(idempotencyKey,version,com.cookie.recipe.operator.version(ifMatch),true) { operator ->
            val source = read(editorialKey,version)
            val id = drafts.save(null,operator,source.metadata,com.cookie.recipe.operator.version(ifMatch),true)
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
