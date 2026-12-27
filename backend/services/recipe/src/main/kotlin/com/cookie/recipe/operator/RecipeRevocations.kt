package com.cookie.recipe.operator

import com.cookie.recipe.*
import com.cookie.recipe.generated.operatorapi.api.RevocationApi
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@OperatorOnly
class RecipeRevocations(private val editors: Editors, private val drafts: DraftStore) : RevocationApi {
    override fun revokeRecipeVersion(editorialKey: String, version: Long, idempotencyKey: UUID, ifMatch: String): Reply {
        val expected = com.cookie.recipe.operator.version(ifMatch)
        return editors.run(idempotencyKey, version, expected, revoke = true) { operator ->
            val card = drafts.card(editorialKey)
            expect(card["edit_version"] as Long, expected)
            val id = card["id"] as UUID
            val inserted = editors.jdbc.update("""INSERT INTO recipe_version_revocations(recipe_id,version_number,revoked_by)
                SELECT recipe_id,version_number,? FROM recipe_versions WHERE recipe_id=? AND version_number=?
                ON CONFLICT DO NOTHING""", operator, id, version)
            if (inserted == 0) {
                if (version < 1 || version > (card["current_version"] as? Long ?: 0L)) throw RecipeFailure("NOT_FOUND", 404)
                throw RecipeFailure("RECIPE_REVOKED", 409)
            }
            editors.jdbc.update("UPDATE recipes SET edit_version=edit_version+1,updated_at=now() WHERE id=?", id)
            drafts.touchReport(operator,id)
            editors.invalidateCatalog()
            mapOf("recipeId" to id, "recipeVersion" to version, "editVersion" to expected+1, "revoked" to true)
        }
    }
}
