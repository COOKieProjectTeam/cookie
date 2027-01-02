package com.cookie.meal_planner.integration

import com.cookie.contracts.planning.*
import com.cookie.platform.web.outgoingTrace
import com.cookie.meal_planner.MealPlannerFailure
import com.cookie.meal_planner.generated.model.PlanningPreferences
import com.cookie.meal_planner.persistence.PlannerPreferences
import com.cookie.meal_planner.application.*
import com.cookie.meal_planner.config.MealPlannerProperties
import com.cookie.meal_planner.domain.*
import com.cookie.meal_planner.domain.Target
import com.cookie.health.client.HealthPlanningClient
import com.cookie.health.client.generated.model.GoalWindow
import com.cookie.health.client.generated.model.ScheduledGoalWindow
import com.cookie.user.client.UserPlanningClient
import com.cookie.user.client.UserPlanningFailure
import com.cookie.user.client.generated.model.*
import com.cookie.user.client.generated.model.PlanningCalendar
import com.cookie.recipe.client.RecipePlanningClient
import com.cookie.recipe.client.RecipeRemoteException
import com.cookie.recipe.client.generated.model.*
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.*
import java.util.UUID

// A westward time-zone change can leave a gap between a closed date and the next opening.
internal val PlanningCalendar.lastStartedDay: LocalDate
    get() = if (awaitingOpening) openDay.minusDays(1) else openDay
internal val PlanningCalendar.nextBoundary: Instant
    get() = (if (awaitingOpening) openedAt else closesAt).toInstant()

// A pending zone becomes authoritative only after User opens the next day.
internal fun PlanningCalendar.nextCheck(deadline: Instant): Instant =
    if (awaitingOpening || timezone != nextTimezone) minOf(deadline,nextBoundary) else deadline

private fun unavailable(): Nothing = throw MealPlannerFailure("DEPENDENCY_UNAVAILABLE",503)
private fun noGoal(): Nothing = throw MealPlannerFailure("NO_CALORIE_GOAL",409)
private fun changed(): Nothing = throw MealPlannerFailure("INPUT_CHANGED",409)

/** Immutable independently versioned inputs. Neither service can override the other's constraints. */
data class PlannerContext(val user: PlanningContext, val preferences: PlanningPreferences)
val PlannerContext.accountId get()=user.accountId
val PlannerContext.calendar get()=user.calendar
val PlannerContext.days get()=user.days
val PlannerContext.safety get()=user.safety
val PlannerContext.planningRevision get()=user.planningRevision
val PlannerContext.contextDigest get()=user.contextDigest + ":" + preferences.revision

internal val PlanningDay.travelSkipped get()=calendarState==PlanningDay.CalendarState.TRAVEL_SKIPPED
internal val PlanningDay.closed get()=calendarState==PlanningDay.CalendarState.CLOSED

// An explicit date wins even when its outcome disables calorie planning.
// Older User responses and persisted snapshots supply only per-day targets.
internal fun PlannerContext.targetsFor(day: PlanningDay): PlanningTargets? =
    if (day.travelSkipped || day.closed) null else day.targets ?: user.goal

fun PlannerContext.week(requireGoals: Boolean = true): WeekInput = with(user) {
    if (!onboardingCompleted) throw MealPlannerFailure("PROFILE_INCOMPLETE",409)
    fun bound(target: HealthNutritionTarget?): Target = when (target?.kind?.value) {
        "POINT" -> Target(null, null, target.center ?: noGoal())
        "RANGE" -> Target(target.low ?: noGoal(),target.high ?: noGoal(),target.center)
        "UPPER_LIMIT" -> Target(null,target.high ?: noGoal())
        "AT_LEAST" -> Target(target.low ?: noGoal(),null)
        else -> noGoal()
    }
    val goals = days.map { day ->
        // A cheat day does not change planning targets or mandatory exclusions.
        if (day.closed && day.localDate >= calendar.openDay) unavailable()
        if (day.travelSkipped || day.closed) GoalDay(day.localDate,emptyList(),skip=true) else {
            val t = targetsFor(day)?.takeIf { it.outcome.value=="CALCULATED" }
            if (t == null) {
                if (requireGoals) noGoal()
                GoalDay(day.localDate, emptyList(), manualOnly = true)
            } else GoalDay(day.localDate,listOf(t.calories,t.proteinG,t.fatG,t.carbsG).map(::bound),t.fiberG?.low)
        }
    }
    WeekInput(ZoneId.of(calendar.nextTimezone),goals,preferences.mealTemplate.map { Meal.valueOf(it.value) },
        safety.restrictions.toSet(),safety.allergies.toSet(),safety.excludedIngredientIds.toSet(),dietPreferences.toSet(),
        BatchPreference.valueOf(preferences.batchCookingPreference.value),
        preferences.preferredDifficulty?.let { Difficulty.valueOf(it.value) },
        preferences.weekdayActiveMinutes,preferences.weekendActiveMinutes,
        avoided=preferences.avoidedIngredientIds.toSet(),
        open=OpenWindow(calendar.openDay,ZoneId.of(calendar.timezone),calendar.openedAt.toInstant(),calendar.closesAt.toInstant()))
}

fun RecipeCandidate.domain(): Candidate {
    val policy = profile.distributionPolicy
    return Candidate(selection.recipeId,selection.recipeVersion,selectionDigest,reviewDigest,
        profile.eligibleMealTypes.map(Meal::valueOf).toSet(),
        allocations.mapKeys { it.key.toInt() }.mapValues { (_,n) -> with(n) {
            Nutrition(calories.toBigDecimal(),proteinG.toBigDecimal(),fatG.toBigDecimal(),carbsG.toBigDecimal(),fiberG.toBigDecimal())
        } }, OutputUnit.valueOf(serving.unit.value),serving.value.toBigDecimal().intValueExact(),baseServings,
        if (!policy.allowed) null else Distribution(policy.maxElapsedHours,policy.storageMode,policy.conditions,policy.reviewed),
        profile.verifiedRestrictions.toSet(),profile.confirmedAllergens.toSet(),ingredientIds.toSet(),
        profile.allergensReviewed && algorithm==1 && policy.reviewed && policy.policyVersion==1,
        favorite=preference=="FAVORITE",discouraged=preference=="DO_NOT_RECOMMEND",
        activeSeconds=profile.activeSeconds,totalSeconds=profile.totalSeconds,
        difficulty=Difficulty.valueOf(profile.difficulty),styles=profile.dietStyles.toSet(),mealPrep=profile.mealPrep)
}

data class Pool(val revision: String, val cards: Map<String,RecipeCandidate>, val truncated: Boolean,
                val empty: Boolean, val nextCursor: String? = null)
data class VerifiedWeek(val menu: Menu,val snapshots: Map<String,RecipePreview>)

class AttemptBudget {
    private val start = System.nanoTime()
    private var calls = 0
    fun check() {
        if (System.nanoTime()-start >= 60_000_000_000L || Thread.currentThread().isInterrupted)
            throw MealPlannerFailure("SEARCH_BUDGET_EXHAUSTED",409)
    }
    fun count() {
        check()
        if (++calls>64) throw MealPlannerFailure("SEARCH_BUDGET_EXHAUSTED",409)
    }
}

@Component
class PlanningSources(
    private val preferences: PlannerPreferences,
    private val mapper: tools.jackson.databind.ObjectMapper,
    private val settings: MealPlannerProperties, private val grants: PlanningGrantProvider,
    private val jobs: com.cookie.meal_planner.persistence.GenerationJobs,
    private val provider: PlanningEntitlementProvider, private val clock: Clock, environment: Environment,
) {
    private val local = environment.activeProfiles.isNotEmpty() && environment.activeProfiles.all { it in setOf("dev","test") }
    private val users = settings.userOrigin.takeIf { it.isNotBlank() }?.let { UserPlanningClient(URI.create(it),local) }
    private val health = settings.healthOrigin.takeIf { it.isNotBlank() }?.let { HealthPlanningClient(URI.create(it),local) }
    private val recipes = settings.recipeOrigin.takeIf { it.isNotBlank() }?.let { RecipePlanningClient(URI.create(it),local) }
    private val verifier = settings.planningIssuer.takeIf { it.isNotBlank() }?.let {
        require(it != settings.issuer && settings.planningJwksPath.isNotEmpty())
        PlanningGrantVerifier(URI.create(it),"meal_planner",Path.of(settings.planningJwksPath),clock)
    }
    init { require(local || !settings.combined) }

    private fun workload(path: String) = Files.newInputStream(Path.of(path)).use {
        it.readNBytes(8193).decodeToString().trim().also { token -> require(token.length in 1..8192) }
    }

    private fun <T> remote(action: () -> T): T = try {
        action()
    } catch (e: MealPlannerFailure) { throw e }
      catch (e: UserPlanningFailure) {
        if (e.code in setOf("PROFILE_INCOMPLETE","NO_CALORIE_GOAL")) throw MealPlannerFailure(requireNotNull(e.code),409)
        unavailable()
    } catch (e: RecipeRemoteException) {
        if (e.status==400 && e.code=="INVALID_CURSOR") throw MealPlannerFailure("INVALID_CURSOR")
        if (e.status==409) changed()
        if (e.status==500) throw MealPlannerFailure("RECIPE_ERROR",503)
        unavailable()
    } catch (_: Exception) { unavailable() }

    fun calendar(period: PlanningPeriod): com.cookie.user.client.generated.model.PlanningCalendar = remote {
        val token = grants.grant(period,null,"user.planning.calendar")
        val trace = outgoingTrace()
        (users ?: unavailable()).call(workload(settings.userWorkloadPath)) {
            it.getPlanningCalendarContext(token,PlanningActivation(period.accountId,period.subscriptionPeriodId),trace)
        }.also { require(it.accountId==period.accountId) }
    }

    fun context(period: PlanningPeriod, duty: Duty, jwt: String? = null, trace: String? = outgoingTrace()): PlannerContext = remote {
        val account = period.accountId
        val token = jwt ?: grants.grant(period,duty,"user.planning.scheduled")
        (users ?: unavailable()).call(workload(settings.userWorkloadPath)) {
            if (jwt!=null) it.getUserPlanningContext(token,PlanningWindow(account,duty.weekStart,duty.weekEnd),trace)
            else it.getScheduledUserPlanningContext(token,
                ScheduledPlanningWindow(account,duty.jobId,duty.cycleId,duty.weekStart,duty.weekEnd),trace)
        }.also { value ->
            require(value.accountId==account && value.safety.accountId==account && value.calendar.accountId==account)
            require(value.planningRevision==value.safety.planningRevision)
            require(value.days.size==7 && value.days.indices.all { value.days[it].localDate==duty.weekStart.plusDays(it.toLong()) })
        }.let { profile ->
            val authorization = jwt ?: grants.grant(period, duty, "health.planning.scheduled")
            val goals = (health ?: unavailable()).call(workload(settings.healthWorkloadPath)) {
                if (jwt != null) it.getHealthPlanningGoals(authorization, GoalWindow(account,duty.weekStart,duty.weekEnd),trace)
                else it.getScheduledHealthPlanningGoals(authorization,
                    ScheduledGoalWindow(account,duty.jobId,duty.cycleId,duty.weekStart,duty.weekEnd),trace)
            }
            PlannerContext(profile.withHealthGoals(goals, mapper),preferences.snapshot(account))
        }
    }

    fun scope(period: PlanningPeriod,duty: Duty) = RecipePlanningScope(period.accountId,duty.jobId,duty.cycleId,
        duty.weekStart,duty.weekEnd,period.revision)

    private fun query(period: PlanningPeriod, duty: Duty, input: WeekInput, explicit: UUID?, meal: Meal? = null): RecipeCandidateQuery {
        // Preferences can change after generation. Explicit edits validate each assigned slot
        // against the recipe's meals in PlanChanges.distribution, independent of the new template.
        val meals = when {
            meal != null -> listOf(meal)
            explicit != null -> Meal.entries
            else -> input.template
        }
        val excluded=if (explicit==null && meal==null) input.excluded+input.avoided else input.excluded
        return RecipeCandidateQuery(scope(period,duty),meals.map { it.name },
            input.restrictions.sorted(),input.allergies.sorted(),excluded.sorted(),explicitRecipeId=explicit)
    }

    /** One signed Recipe page per search. A configuration offers at most two serving sizes. */
    fun search(period: PlanningPeriod, duty: Duty, input: WeekInput, budget: AttemptBudget,
               jwt: String, explicit: UUID?, titleContains: String?, cursor: String?, binding: String,
               meal: Meal? = null): Pool {
        require(titleContains.orEmpty().length <= 160 && '\u0000' !in titleContains.orEmpty())
        if (cursor != null && cursor.length !in 1..2048) throw MealPlannerFailure("INVALID_CURSOR")
        val request = query(period,duty,input,explicit,meal).copy(
            titleContains=titleContains, cursor=cursor, alternativeScope=binding)
        return remote {
            budget.count()
            val page = (recipes ?: unavailable()).candidates(request,workload(settings.recipeWorkloadPath),
                jwt,false,outgoingTrace())
            require(page.items.size <= 15)
            Pool(page.revision,page.items.associateBy { it.selectionDigest },page.nextCursor != null,
                page.catalogEmpty,page.nextCursor)
        }
    }

    fun candidates(period: PlanningPeriod,duty: Duty,input: WeekInput,budget: AttemptBudget,
                   jwt: String?=null,explicit: UUID?=null,trace: String?=outgoingTrace()): Pool = remote {
        val token = jwt ?: grants.grant(period,duty,"recipe.planning.candidates")
        val query = query(period,duty,input,explicit)
        val cards = linkedMapOf<String,RecipeCandidate>()
        var cursor: String? = null
        var pages = 0
        var revision: String? = null
        var empty: Boolean
        var truncated = false
        do {
            budget.count()
            val page = (recipes ?: unavailable()).candidates(query.copy(cursor=cursor),
                workload(settings.recipeWorkloadPath),token,jwt==null,trace)
            if (revision!=null && page.revision!=revision) changed()
            revision = page.revision
            empty = page.catalogEmpty
            require(page.items.size<=50)
            for (item in page.items) {
                if (cards.size==1500) { truncated=true; break }
                cards.putIfAbsent(item.selectionDigest,item)
            }
            cursor=page.nextCursor
            pages++
        } while (cursor!=null && cards.size<1500 && pages<32)
        Pool(requireNotNull(revision),cards,truncated || cursor!=null,empty)
    }

    fun exact(period: PlanningPeriod,duty: Duty,pool: Pool,menu: Menu,budget: AttemptBudget,
              jwt: String?=null,trace: String?=outgoingTrace()): VerifiedWeek? = remote {
        val token = jwt ?: grants.grant(period,duty,"recipe.planning.resolve")
        val result = mutableMapOf<String,RecipePreview>()
        val pending = ArrayDeque(menu.cooks.chunked(10))
        while (pending.isNotEmpty()) {
            val chunk = pending.removeFirst()
            val batch = RecipeBatchQuery(scope(period,duty),pool.revision,chunk.map { cook ->
                val card = cook.candidate
                RecipePlanningCook(card.recipeId,card.version,card.digest,card.review,cook.requestedServings)
            })
            budget.count()
            val resolved = try {
                (recipes ?: unavailable()).resolve(batch,workload(settings.recipeWorkloadPath),token,jwt==null,trace)
            } catch (failure: RecipeRemoteException) {
                if (failure.status!=500 || failure.code!="SNAPSHOT_TOO_LARGE" || chunk.size==1) throw failure
                val middle = chunk.size / 2
                pending.addFirst(chunk.drop(middle))
                pending.addFirst(chunk.take(middle))
                continue
            }
            if (resolved.revision!=pool.revision || resolved.items.size!=chunk.size) changed()
            for ((cook,row) in chunk.zip(resolved.items)) {
                if (row.errorCode!=null) return@remote null
                val card=pool.cards.getValue(cook.candidate.digest)
                val details=row.composition ?: return@remote null
                if (row.selectionDigest!=card.selectionDigest || details.selection!=card.selection ||
                    details.requestedServings!=cook.requestedServings || details.serving!=card.serving ||
                    details.baseServings!=card.baseServings || details.basisYield.unit!=card.serving.unit ||
                    details.basisYield.value.toBigDecimal().longValueExact()!=cook.expectedYield ||
                    row.allocations!=card.allocations || details.allergens.map { it.value }.toSet()!=card.profile.confirmedAllergens.toSet() ||
                    details.lines.map { it.ingredientId }.toSet()!=card.ingredientIds.toSet()) return@remote null
                result[card.selectionDigest]=details
            }
        }
        VerifiedWeek(menu,result)
    }

    fun pins(period: PlanningPeriod, duty: Duty, jwt: String, cooks: List<RecipePlanningCook>): List<Boolean> = remote {
        var revision:String?=null
        cooks.chunked(10).flatMap { rows ->
            val batch=(recipes ?: unavailable()).pins(RecipePinQuery(scope(period,duty),rows),
                workload(settings.recipeWorkloadPath),jwt,outgoingTrace())
            if (revision!=null && revision!=batch.revision) changed()
            revision=batch.revision
            require(batch.allowed.size==rows.size)
            batch.allowed
        }
    }

    fun publication(period: PlanningPeriod,duty: Duty): Instant = remote {
        val current=jobs.requireCoverage(provider.period(period.accountId))
        if (current != period) changed()
        val token = grants.grant(period,duty,"meal_planner.publish")
        val assignment = Assignment(period.accountId,duty.jobId,duty.cycleId,duty.weekStart,duty.weekEnd)
        val grant = (verifier ?: unavailable()).verify(token,"meal_planner.publish",period.accountId,assignment,period.subscriptionPeriodId)
        if (grant.grantId!=duty.grantId || grant.revision!=period.revision) changed()
        minOf(grant.validUntil,current.validUntil)
    }
}
