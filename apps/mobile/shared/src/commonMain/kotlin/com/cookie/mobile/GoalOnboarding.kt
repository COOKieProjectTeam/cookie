package com.cookie.mobile

import com.cookie.mobile.generated.api.HealthApi
import com.cookie.mobile.generated.api.ProfileApi
import com.cookie.mobile.generated.infrastructure.HttpResponse
import com.cookie.mobile.generated.model.*
import io.ktor.client.call.body
import io.ktor.client.plugins.ResponseException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.uuid.Uuid

/** Owner-scoped, device-only secure storage. Atomically replace before sending, erase on logout/deletion. */
interface SecureGoalStore {
    suspend fun load(owner: String): PendingGoalCommand?
    suspend fun replace(owner: String, pending: PendingGoalCommand?)
}

sealed class PendingGoalCommand(val key: String) {
    class Save(key: String, val patch: ProfilePatch) : PendingGoalCommand(key)
    class Accept(key: String, val body: HealthGoalAcceptance) : PendingGoalCommand(key)
    class Water(key: String, val body: HealthWaterCommand) : PendingGoalCommand(key)
    final override fun toString() = "PendingGoalCommand([redacted])"
}

class GoalFailure(val status: Int, val code: String?, val field: String?) : Exception("Goal request failed") {
    val retryable get() = status == 0 || status == 401 || status == 408 || status == 429 || status >= 500
}

sealed interface OnboardingStep {
    class ProfileRequired(val profile: Profile) : OnboardingStep
    class Health(val state: HealthGoalState) : OnboardingStep
}

class GoalPreview internal constructor(val input: HealthAssessmentInput, val result: HealthAssessmentPreview) {
    val choice get() = when (result.outcome) {
        HealthAssessmentPreview.Outcome.NO_CALORIE_GOAL -> "Сбалансированное питание без подсчёта калорий"
        HealthAssessmentPreview.Outcome.MAINTENANCE_PREVIEW_AVAILABLE -> "Рассчитать поддержание веса"
        HealthAssessmentPreview.Outcome.CALCULATED ->
            if (result.personalOnly) "Сохранить личные ориентиры" else "Подтвердить цель"
    }

    /** The caller explicitly selects maintenance and reviews the new preview before confirming. */
    fun maintenance() = input.copy(weeklyChangeKg = 0.0, targetWeightKg = null, manual = null)
}

/** Bind both API instances to the same authenticated session. Recreate on token rotation. */
class GoalOnboarding(
    private val owner: String,
    private val user: ProfileApi,
    private val health: HealthApi,
    private val store: SecureGoalStore,
) {
    private val gate = Mutex()

    suspend fun resume(): OnboardingStep = gate.withLock {
        val pending = store.load(owner)
        if (pending != null) return@withLock submit(pending)
        val profile = call { user.getProfile() }
        check(profile.userId == owner)
        advance(profile)
    }

    private suspend fun advance(profile: Profile): OnboardingStep =
        if (profile.nextStep == Profile.NextStep.PROFILE) OnboardingStep.ProfileRequired(profile)
        else OnboardingStep.Health(call { health.getHealthGoals() })

    suspend fun saveProfile(patch: ProfilePatch) = start(PendingGoalCommand.Save(Uuid.random().toString(), patch))

    suspend fun preview(input: HealthAssessmentInput): GoalPreview = gate.withLock {
        check(store.load(owner) == null)
        GoalPreview(input, call { health.calculateNutritionAssessment(input) })
    }

    suspend fun confirm(preview: GoalPreview, acceptWithoutNumbers: Boolean = false): OnboardingStep {
        require((preview.result.outcome == HealthAssessmentPreview.Outcome.NO_CALORIE_GOAL) == acceptWithoutNumbers)
        val body = HealthGoalAcceptance(preview.input, requireNotNull(preview.result.receipt), acceptWithoutNumbers)
        return start(PendingGoalCommand.Accept(Uuid.random().toString(), body))
    }

    suspend fun setWater(revision: Long, targetMl: Int?) = start(
        PendingGoalCommand.Water(Uuid.random().toString(), HealthWaterCommand(revision, targetMl)),
    )

    private suspend fun start(command: PendingGoalCommand) = gate.withLock {
        check(store.load(owner) == null) { "Resume pending command first" }
        store.replace(owner, command)
        submit(command)
    }

    private suspend fun submit(command: PendingGoalCommand): OnboardingStep {
        try {
            val result = when (command) {
                is PendingGoalCommand.Save -> {
                    val saved = call { user.updateProfile(command.key, command.patch) }
                    check(saved.userId == owner)
                    store.replace(owner, null)
                    return advance(saved)
                }
                is PendingGoalCommand.Accept -> call { health.acceptHealthGoal(command.key, command.body) }
                is PendingGoalCommand.Water -> call { health.setHealthWaterGoal(command.key, command.body) }
            }
            store.replace(owner, null)
            return OnboardingStep.Health(result)
        } catch (failure: GoalFailure) {
            if (!failure.retryable) store.replace(owner, null)
            throw failure
        }
    }

    private suspend fun <T : Any> call(request: suspend () -> HttpResponse<T>): T = try {
        currentCoroutineContext().ensureActive()
        val response = request()
        if (!response.success) throw failure(response.response)
        response.body()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: GoalFailure) {
        throw error
    } catch (error: ResponseException) {
        throw failure(error.response)
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        throw GoalFailure(0, null, null)
    }

    private suspend fun failure(response: io.ktor.client.statement.HttpResponse): GoalFailure {
        val error = try {
            response.body<JsonObject>()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        return GoalFailure(response.status.value, error?.get("code")?.jsonPrimitive?.content,
            error?.get("field")?.jsonPrimitive?.content)
    }
}
