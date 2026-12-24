package com.cookie.meal_planner.persistence

import com.cookie.meal_planner.generated.model.*
import org.springframework.stereotype.Repository
import java.util.UUID

/** Revision one is the implicit default. All writes hold the account's exclusive lock. */
@Repository
class PlannerPreferences(private val db: MealPlannerDatabase) {
    fun snapshot(account: UUID) = db.forAccount(account) { read(account) }

    fun read(account: UUID): PlanningPreferences = db.jdbc.query(
        "SELECT * FROM planner_preferences WHERE account_id=?", { rs,_ ->
            PlanningPreferences(rs.getLong("revision"),
                (rs.getArray("meal_template").array as Array<*>).map { PlanningMeal.valueOf(it as String) },
                (rs.getArray("avoided_ingredients").array as Array<*>).map { it as UUID },
                PlanningBatch.valueOf(rs.getString("batch_cooking_preference")),
                rs.getObject("weekday_active_minutes") as Int?,rs.getObject("weekend_active_minutes") as Int?,
                rs.getString("preferred_difficulty")?.let(PlanningDifficulty::valueOf))
        },account).singleOrNull() ?: PlanningPreferences(1,
            listOf(PlanningMeal.BREAKFAST,PlanningMeal.LUNCH,PlanningMeal.DINNER,PlanningMeal.SNACK),
            emptyList(),PlanningBatch.SOMETIMES)

    fun checkRevision(account: UUID, revision: Long) {
        if (read(account).revision!=revision) conflict("INPUT_CHANGED")
    }

    fun patch(account: UUID, change: PlanningPreferencesPatch): PlanningPreferences {
        val old=read(account)
        if (old.revision!=change.expectedRevision) conflict("VERSION_CONFLICT")
        val reset=change.resetFields.orEmpty().map { it.value }
        require(reset.distinct()==reset)
        fun <T> update(name: String,value: T?,prior: T?): T? {
            if (name !in reset) return value ?: prior
            require(value==null)
            return null
        }
        val template=change.mealTemplate ?: old.mealTemplate
        val avoid=change.avoidedIngredientIds ?: old.avoidedIngredientIds
        require(template.size in 2..4 && template.distinct()==template)
        require(avoid.size<=256 && avoid.distinct()==avoid)
        require(listOfNotNull(change.weekdayActiveMinutes,change.weekendActiveMinutes).all { it>0 })
        val next=old.copy(mealTemplate=template,avoidedIngredientIds=avoid.sorted(),
            weekdayActiveMinutes=update("weekdayActiveMinutes",change.weekdayActiveMinutes,old.weekdayActiveMinutes),
            weekendActiveMinutes=update("weekendActiveMinutes",change.weekendActiveMinutes,old.weekendActiveMinutes),
            preferredDifficulty=update("preferredDifficulty",change.preferredDifficulty,old.preferredDifficulty),
            batchCookingPreference=change.batchCookingPreference ?: old.batchCookingPreference)
        if (next==old) return old
        db.jdbc.update("""INSERT INTO planner_preferences(account_id,revision,meal_template,avoided_ingredients,
            weekday_active_minutes,weekend_active_minutes,preferred_difficulty,batch_cooking_preference)
            VALUES(?,?,?::text[],?::uuid[],?,?,?,?) ON CONFLICT(account_id) DO UPDATE SET
            revision=excluded.revision,meal_template=excluded.meal_template,avoided_ingredients=excluded.avoided_ingredients,
            weekday_active_minutes=excluded.weekday_active_minutes,weekend_active_minutes=excluded.weekend_active_minutes,
            preferred_difficulty=excluded.preferred_difficulty,batch_cooking_preference=excluded.batch_cooking_preference""",
            account,old.revision+1,template.joinToString(",","{","}") { it.value },
            next.avoidedIngredientIds.joinToString(",","{","}"),next.weekdayActiveMinutes,next.weekendActiveMinutes,
            next.preferredDifficulty?.value,next.batchCookingPreference.value)
        return next.copy(revision=old.revision+1)
    }
}
