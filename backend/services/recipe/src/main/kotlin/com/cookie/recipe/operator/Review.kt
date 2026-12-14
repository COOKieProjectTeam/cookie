package com.cookie.recipe.operator

import com.cookie.recipe.*
import com.cookie.recipe.persistence.planningProfiles
import com.cookie.recipe.domain.*
import com.cookie.recipe.generated.operatorapi.api.ReviewApi
import com.cookie.recipe.generated.operatorapi.model.DraftPreview
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@OperatorOnly
class Review(private val editors: Editors, private val drafts: DraftStore, private val factory: SnapshotFactory) : ReviewApi {
    private val jdbc get() = editors.jdbc
    private val mapper get() = editors.mapper

    override fun reviewRecipeDraft(editorialKey: String, idempotencyKey: UUID, ifMatch: String) =
        editors.run(idempotencyKey,expected=version(ifMatch),planningReview=editorialKey) { operator ->
            val publication = factory.snapshot(editorialKey,version(ifMatch))
            val profiles = publication.planningProfiles(mapper)
            for (review in profiles) editors.audit(operator, "planning_profile", publication.recipeId,
                publication.version-1, publication.version, review.reviewDigest)
            val digest = mapper.digest(publication)
            jdbc.update("""UPDATE recipe_drafts SET review_digest=?,validation_state='REVIEWED',updated_by=?,updated_at=now()
                WHERE recipe_id=?""",digest,operator,publication.recipeId)
            jdbc.update("UPDATE recipes SET edit_version=edit_version+1 WHERE id=?",publication.recipeId)
            drafts.touchReport(operator,publication.recipeId)
            val doc = publication.metadata
            mapOf("title" to doc.text("title"),"type" to doc.text("type"),"recipeVersion" to publication.version,
                "isDemo" to doc.path("isDemo").asBoolean(),"catalogVisible" to doc.path("catalogVisible").asBoolean(),
                "recipeId" to publication.recipeId,"editorialKey" to editorialKey,"editVersion" to version(ifMatch)+1,
                "reviewDigest" to digest,"variants" to publication.variants)
        }

    override fun previewRecipeDraft(editorialKey: String, draftPreview: DraftPreview) = editors.run {
        val card = factory.snapshot(editorialKey,drafts.card(editorialKey)["edit_version"] as Long)
        val selection = mapper.convertValue(draftPreview.selection,Selection::class.java)
        require(selection.recipeId==card.recipeId && selection.recipeVersion==card.version)
        val selected = card.variants.singleOrNull { it.variant.variantId==selection.variantId } ?: throw RecipeFailure("INVALID_SELECTION")
        mapper.document(RecipeResolver(selected.variant).resolve(selection,draftPreview.servings))
    }
}
