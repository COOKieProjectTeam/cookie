package com.cookie.recipe.transport

import com.cookie.recipe.RecipeFailure
import com.cookie.recipe.application.SearchIngredients
import com.cookie.recipe.domain.Ingredient
import com.cookie.recipe.domain.normalize
import com.cookie.recipe.generated.api.RecipesApi
import com.cookie.recipe.generated.model.*
import com.cookie.recipe.persistence.RecipeDatabase
import com.cookie.recipe.security.Cursors
import com.cookie.recipe.security.IdentityTokens
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import java.util.UUID

@Controller
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = ["cookie.recipe.mode"], havingValue = "api", matchIfMissing = true)
class RecipesController(
    private val db: RecipeDatabase,
    private val tokens: IdentityTokens,
    private val request: HttpServletRequest,
    private val cursors: Cursors,
) : RecipesApi {
    private fun account(): UUID {
        val header = request.getHeaders("Authorization").toList().singleOrNull()
        if (header == null || !header.startsWith("Bearer ")) throw RecipeFailure("INVALID_ACCESS_TOKEN", 401)
        return tokens.verify(header.removePrefix("Bearer "))
    }

    private val search = SearchIngredients { term, after, limit ->
        db.jdbc.query("""
            SELECT id,name,state,base_unit FROM ingredients i
            WHERE active AND discoverable AND (?::uuid IS NULL OR id > ?)
              AND (strpos(normalized_name,?) > 0 OR EXISTS (
                SELECT 1 FROM ingredient_aliases WHERE ingredient_id=i.id AND strpos(normalized_alias,?) > 0))
            ORDER BY id LIMIT ?
        """, { row, _ -> Ingredient(row.getObject(1, UUID::class.java), row.getString(2), row.getString(3), row.getString(4)) },
            after, after, term, term, limit)
    }

    override fun searchIngredients(q: String, cursor: String?, limit: Int?): ResponseEntity<RecipeIngredientPage> {
        val user = account()
        return db.forAccount(user) {
            val size = limit ?: 20
            val scope = "$user:ingredients:${normalize(q)}:$size"
            val revision = db.revision()
            val found = search.search(q, cursors.after(cursor, scope, revision)?.let(UUID::fromString), size)
            val items = found.take(size).map { RecipeIngredientRef(it.id, it.name, it.state, it.baseUnit) }
            val next = if (found.size > size) cursors.issue(scope, revision, items.last().ingredientId.toString()) else null
            ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(RecipeIngredientPage(items, next))
        }
    }
}
