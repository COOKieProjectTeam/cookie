package com.cookie.recipe.transport

import com.cookie.recipe.RecipeFailure
import com.cookie.recipe.application.SearchIngredients
import com.cookie.recipe.domain.Ingredient
import com.cookie.recipe.domain.normalize
import com.cookie.recipe.generated.api.RecipesApi
import com.cookie.recipe.generated.model.*
import com.cookie.recipe.persistence.RecipeDatabase
import com.cookie.recipe.persistence.Catalog
import com.cookie.recipe.persistence.Filters
import com.cookie.recipe.domain.Selection
import com.cookie.recipe.security.Cursors
import com.cookie.recipe.security.IdentityTokens
import jakarta.servlet.http.HttpServletRequest
import com.cookie.platform.web.validateCommandKey
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import java.util.UUID

@Controller
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = ["cookie.recipe.mode"], havingValue = "api", matchIfMissing = true)
class RecipesController(
    private val db: RecipeDatabase,
    private val tokens: IdentityTokens,
    private val commands: com.cookie.recipe.persistence.Commands,
    private val planned: com.cookie.recipe.persistence.PlannedStarts,
    private val cooking: com.cookie.recipe.persistence.Cooking,
    private val catalog: Catalog,
    private val request: HttpServletRequest,
    private val cursors: Cursors,
) : RecipesApi {
    @org.springframework.web.bind.annotation.ModelAttribute
    fun validateHeaders() = request.validateCommandKey()

    private fun account(): UUID {
        val header = request.getHeaders("Authorization").toList().singleOrNull()
        if (header == null || !header.startsWith("Bearer ")) throw RecipeFailure("INVALID_ACCESS_TOKEN", 401)
        return tokens.verify(header.removePrefix("Bearer "))
    }

    private inline fun <reified T : Any> ok(value: Any) = ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(catalog.mapper.convertValue(value,T::class.java))

    override fun listRecipes(q: String?, ingredientIds: List<UUID>?, mealType: String?, diet: List<RecipeDietType>?,
        cuisine: String?, type: String?, maxTotalMinutes: Int?, minCalories: String?, maxCalories: String?,
        mealPrep: Boolean?, sort: String?, limit: Int?, cursor: String?, favorite: Boolean?): ResponseEntity<RecipeSummaryPage> {
        val user = account()
        val filters = Filters(normalize(q.orEmpty()),ingredientIds.orEmpty().sortedBy { it.toString() },mealType,
            diet.orEmpty().map { it.value }.sorted(),cuisine,type,maxTotalMinutes,minCalories?.toBigDecimal(),
            maxCalories?.toBigDecimal(),mealPrep,sort ?: "RELEVANCE",limit ?: 20,favorite)
        return db.forAccount(user) {
            db.lockCatalog()
            ok<RecipeSummaryPage>(catalog.list(user,filters,cursor))
        }
    }

    override fun getRecipe(recipeId: UUID, variantId: UUID?, recipeVersion: Long?, repeatFromSessionId: UUID?): ResponseEntity<RecipeDetails> {
        val user = account()
        require(variantId==null || recipeVersion!=null)
        val rights = catalog.rights(user)
        if (repeatFromSessionId!=null) {
            require(variantId==null && recipeVersion==null)
            return db.forAccount(user) {
                db.lockCatalog()
                ok<RecipeDetails>(cooking.repeat(user,recipeId,repeatFromSessionId,rights()))
            }
        }
        return db.forAccount(user) { ok<RecipeDetails>(catalog.details(user,catalog.current(recipeId,recipeVersion),rights(),variantId)) }
    }

    override fun setRecipePreference(recipeId: UUID, idempotencyKey: UUID, recipePreferenceInput: RecipePreferenceInput) =
        ok<RecipePreferenceState>(commands.preference(account(),recipeId,idempotencyKey,recipePreferenceInput.preference.value).result)

    override fun previewRecipe(recipeId: UUID, recipePreviewInput: RecipePreviewInput): ResponseEntity<RecipePreview> {
        val user = account()
        val rights = catalog.rights(user)
        val selection = catalog.mapper.convertValue(recipePreviewInput.selection,Selection::class.java)
        return db.forAccount(user) {
            val card = catalog.current(recipeId,selection.recipeVersion)
            ok<RecipePreview>(catalog.resolve(card,rights(),selection,recipePreviewInput.servings))
        }
    }

    private fun RecipeOutputAmount.output() = com.cookie.recipe.domain.Output(value,unit.value)
    private fun created(receipt: com.cookie.recipe.persistence.Receipt) =
        ResponseEntity.status(if (receipt.replay) 200 else 201).cacheControl(CacheControl.noStore())
            .body(catalog.mapper.convertValue(receipt.result,RecipeCookingSession::class.java))

    override fun startCookingSession(recipeId: UUID, idempotencyKey: UUID, recipeStartInput: RecipeStartInput): ResponseEntity<RecipeCookingSession> {
        recipeStartInput.plannedCookId?.let { cook ->
            val header=request.getHeaders("Authorization").toList().singleOrNull()
            if(header==null || !header.startsWith("Bearer ")) throw RecipeFailure("INVALID_ACCESS_TOKEN",401)
            val jwt=header.drop(7)
            val principal=tokens.authenticate(jwt)
            val selected=catalog.mapper.convertValue(recipeStartInput.selection,Selection::class.java)
            require(recipeId==selected.recipeId)
            return created(planned.start(principal.accountId,jwt,principal.validUntil,idempotencyKey,cook,selected,
                recipeStartInput.servings,com.cookie.platform.web.outgoingTrace()))
        }
        val user = account()
        return created(cooking.start(user,idempotencyKey,recipeId,
            catalog.mapper.convertValue(recipeStartInput.selection,Selection::class.java),recipeStartInput.servings,null))
    }

    override fun createCompletedCookingSession(recipeId: UUID, idempotencyKey: UUID, recipeQuickInput: RecipeQuickInput) =
        created(cooking.start(account(),idempotencyKey,recipeId,catalog.mapper.convertValue(recipeQuickInput.selection,Selection::class.java),
            recipeQuickInput.servings,recipeQuickInput.actualYield?.output(),completed=true))

    override fun getCookingSession(sessionId: UUID): ResponseEntity<RecipeCookingSession> {
        val user = account()
        return db.forAccount(user) { ok<RecipeCookingSession>(cooking.get(user,sessionId)) }
    }

    override fun completeCookingSession(sessionId: UUID, idempotencyKey: UUID, recipeCompleteInput: RecipeCompleteInput) =
        ok<RecipeCookingSession>(cooking.change(account(),idempotencyKey,sessionId,recipeCompleteInput.version,"complete",
            recipeCompleteInput.actualYield?.output()).result)

    override fun updateCookingSessionStep(sessionId: UUID, idempotencyKey: UUID, recipeStepInput: RecipeStepInput) =
        ok<RecipeCookingSession>(cooking.change(account(),idempotencyKey,sessionId,recipeStepInput.version,"step",
            null,recipeStepInput.currentStepIndex).result)

    override fun cancelCookingSession(sessionId: UUID, idempotencyKey: UUID, recipeCancelInput: RecipeCancelInput) =
        ok<RecipeCookingSession>(cooking.change(account(),idempotencyKey,sessionId,recipeCancelInput.version,"cancel",null).result)

    override fun updateCookingSessionYield(sessionId: UUID, idempotencyKey: UUID, recipeYieldInput: RecipeYieldInput) =
        ok<RecipeCookingSession>(cooking.change(account(),idempotencyKey,sessionId,recipeYieldInput.version,"yield",
            recipeYieldInput.actualYield.output()).result)

    override fun getCookingHistory(recipeId: UUID?, status: String?, cursor: String?, limit: Int?): ResponseEntity<RecipeHistoryPage> {
        val user = account()
        return db.forAccount(user) { ok<RecipeHistoryPage>(cooking.history(user,recipeId,status,cursor,limit ?: 20)) }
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
            val term = normalize(q)
            val scope = "$user:ingredients:$term:$size"
            val revision = db.revision()
            val found = search.search(term, cursors.after(cursor, scope, revision)?.let(UUID::fromString), size)
            val items = found.take(size).map { RecipeIngredientRef(it.id, it.name, it.state, it.baseUnit) }
            val next = if (found.size > size) cursors.issue(scope, revision, items.last().ingredientId.toString()) else null
            ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(RecipeIngredientPage(items, next))
        }
    }
}
