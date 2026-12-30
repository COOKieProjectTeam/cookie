package com.cookie.meal_planner.client

import com.cookie.meal_planner.client.generated.model.RecipeSelection
import java.time.OffsetDateTime
import java.util.UUID

/** Compile-only vocabulary of the v1 Recipe caller. No HTTP, no successful decision.
 * The old binary must drain against Planner v1 before either service switches. */
@Suppress("UNUSED_PARAMETER")
fun <T> MealPlannerClient.call(token:String, request:(LegacyRecipe)->T):T =
    throw PlannerRemoteFailure(503,"PLANNER_UPGRADE_REQUIRED")

interface LegacyRecipe {
    fun reservePlannedCook(id:UUID,token:String,input:CookReservationInput,trace:String?):CookReservation
    fun settlePlannedCook(id:UUID,input:CookDecision,trace:String?):ReservationState
    fun updatePlannedCookSession(id:UUID,input:SessionFact,trace:String?):ReservationState
}
interface CookReservation {
    val accountId:UUID
    val attemptId:UUID
    val plannedCookId:UUID
    val requestedServings:Int
    val selection:RecipeSelection
    val validUntil:OffsetDateTime
    val periodId:UUID
    val selectionDigest:String
    val reviewDigest:String
}
interface ReservationState { val state:String }
class CookReservationInput(val accountId:UUID,val attemptId:UUID)
class CookDecision(val accountId:UUID,val cook:UUID,val outcome:Outcome,val session:UUID?) {
    enum class Outcome { COMMITTED, ABORTED }
}
class SessionFact(val accountId:UUID,val session:UUID,val version:Long,val status:Status,val amount:String?,val at:OffsetDateTime?) {
    enum class Status { IN_PROGRESS, COMPLETED, CANCELLED }
}
