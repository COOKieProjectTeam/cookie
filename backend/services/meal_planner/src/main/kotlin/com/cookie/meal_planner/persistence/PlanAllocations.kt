package com.cookie.meal_planner.persistence

import com.cookie.meal_planner.domain.Meal
import com.cookie.meal_planner.integration.PlanningCard
import com.cookie.recipe.client.generated.model.RecipePreview
import org.springframework.stereotype.Repository
import tools.jackson.databind.ObjectMapper
import java.math.BigDecimal
import java.util.UUID

/** Automatic publication and edits persist the same verified snapshots in the caller's transaction. */
@Repository
class PlanAllocations(private val db: MealPlannerDatabase, private val mapper: ObjectMapper) {
    private fun json(value: Any) = mapper.writeValueAsString(value)

    fun cook(account: UUID, plan: UUID, id: UUID, family: UUID, card: PlanningCard, details: RecipePreview) {
        val raw=card.recipe
        require(raw.selection == details.selection)
        val snapshot = mapOf("title" to raw.title, "candidate" to card.snapshot(mapper), "composition" to details)
        db.jdbc.update("""INSERT INTO planned_cooks(account_id,plan_id,planned_cook_id,purchase_family_id,
            recipe_id,recipe_version,selection,selection_digest,review_digest,snapshot,base_servings,
            requested_servings,serving_size,planned_unit,expected_yield,status)
            VALUES(?,?,?,?,?,?,?::jsonb,?,?,?::jsonb,?,?,?,?,?,'PLANNED')""",
            account, plan, id, family, raw.selection.recipeId, raw.selection.recipeVersion, json(raw.selection),
            raw.selectionDigest, raw.reviewDigest, json(snapshot), raw.baseServings.toBigDecimal(),
            details.requestedServings.toBigDecimal(), raw.serving.value.toBigDecimal(), raw.serving.unit.value,
            details.basisYield.value.toBigDecimal())
    }

    fun item(account: UUID, plan: UUID, day: UUID, id: UUID, cook: UUID, card: PlanningCard,
             meal: Meal, position: Int, halves: Int, skipped: Boolean=false) {
        val raw=card.recipe
        val count = halves.toBigDecimal().divide(BigDecimal.TWO)
        db.jdbc.update("""INSERT INTO plan_items(account_id,plan_id,plan_item_id,day_id,planned_cook_id,
            meal_type,position,serving_size,planned_unit,serving_count,planned_amount,nutrition,skipped_at)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?::jsonb,CASE WHEN ? THEN clock_timestamp() END)""",
            account, plan, id, day, cook, meal.name, position, raw.serving.value.toBigDecimal(), raw.serving.unit.value,
            count, card.domain().amount(halves), json(raw.allocations.getValue(halves.toString())),skipped)
    }
}
