package com.cookie.user.transport

import com.cookie.user.application.UserService
import com.cookie.user.domain.*
import com.cookie.user.generated.api.ProfileApi
import com.cookie.user.generated.model.*
import com.cookie.user.security.IdentityTokens
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import org.springframework.web.servlet.HandlerMapping
import java.math.BigDecimal
import java.net.URI
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import com.cookie.user.persistence.GoalAttempts
import com.cookie.user.persistence.AcceptedGoalHistory
import java.time.YearMonth
import java.util.UUID
import com.cookie.user.generated.model.Profile as ProfileDto
import com.cookie.user.generated.model.NutritionGoal as GoalDto
import com.cookie.user.generated.model.HydrationGoal as WaterDto
import com.cookie.user.generated.model.GoalHistoryPage as HistoryDto

@Controller
class ProfileController(private val service:UserService,private val tokens:IdentityTokens,private val request:HttpServletRequest,
    private val attempts: GoalAttempts, private val goals: AcceptedGoalHistory, private val mapper: ObjectMapper):ProfileApi {
    private fun principal(): com.cookie.platform.web.security.IdentityAccessTokenVerifier.Principal {
        val headers=request.getHeaders("Authorization").toList()
        if(headers.size!=1 || !headers.single().startsWith("Bearer ",true)) throw UserFailure("INVALID_ACCESS_TOKEN",401)
        return tokens.authenticate(headers.single().substring(7))
    }
    private fun account() = principal().accountId
    private fun commandKey(key: UUID): UUID {
        val raw = request.getHeaders("Idempotency-Key").toList().singleOrNull()
        ensure(key.toString().equals(raw, ignoreCase = true))
        return key
    }

    private fun <T> ok(value:T)=ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value)
    override fun getProfile()=ok(service.profile(account()).dto())
    override fun updateProfile(idempotencyKey:UUID,profilePatch:ProfilePatch):ResponseEntity<ProfileDto> {
        val p=profilePatch
        return ok(service.update(account(),commandKey(idempotencyKey),ProfileChange(p.version,p.heightCm?.let(BigDecimal::valueOf),
            p.activityLevel?.value?.let(com.cookie.user.domain.ActivityLevel::valueOf),p.timezone,p.locale?.value,
            p.dietPreferences?.map { com.cookie.user.domain.DietType.valueOf(it.value) }?.sortedBy { it.name }?.toSet(),
            p.allergies?.map { com.cookie.user.domain.Allergen.valueOf(it.value) }?.sortedBy { it.name }?.toSet())).dto())
    }
    override fun getCurrentGoal(): ResponseEntity<GoalDto> = ok(mapper.treeToValue(goals.current(account()), GoalDto::class.java))
    override fun getGoalHistory(cursor: String?, limit: Int): ResponseEntity<HistoryDto> =
        ok(mapper.treeToValue(goals.page(account(), cursor, limit), HistoryDto::class.java))

    override fun completeOnboarding(idempotencyKey: UUID, goalAcceptance: GoalAcceptance): ResponseEntity<GoalAttempt> =
        accept(idempotencyKey, goalAcceptance, "INITIAL")

    override fun acceptNutritionAssessment(idempotencyKey: UUID, goalAcceptance: GoalAcceptance): ResponseEntity<GoalAttempt> =
        accept(idempotencyKey, goalAcceptance, "RECALC")

    private fun accept(key: UUID, request: GoalAcceptance, purpose: String): ResponseEntity<GoalAttempt> {
        val value = attempts.accept(account(), commandKey(key), purpose, request.receipt, mapper.valueToTree<JsonNode>(request.input))
        val response = mapper.treeToValue(value, GoalAttempt::class.java)
        return ResponseEntity.accepted().location(URI.create(response.statusUrl)).cacheControl(CacheControl.noStore()).body(response)
    }

    override fun getCurrentGoalAttempt(): ResponseEntity<GoalAttempt> =
        ok(mapper.treeToValue(attempts.current(account()), GoalAttempt::class.java))

    override fun getGoalAttempt(onboardingId: UUID): ResponseEntity<GoalAttempt> {
        val user = account()
        val path = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE) as? Map<*, *>
        ensure(onboardingId.toString().equals(path?.get("onboardingId") as? String, ignoreCase = true))
        return ok(mapper.treeToValue(attempts.read(user, onboardingId), GoalAttempt::class.java))
    }

    override fun getHydrationGoal()=ok(service.hydration(account()).dto())
    override fun setHydrationGoal(idempotencyKey:UUID,hydrationGoalInput:HydrationGoalInput)=ok(service.setHydration(account(),commandKey(idempotencyKey),hydrationGoalInput.targetMl).dto())

    override fun listCheatDays(month: String): ResponseEntity<CheatDayMonth> {
        val user = principal()
        ensure(request.getParameterValues("month")?.size == 1 && month.matches(Regex("[0-9]{4}-(0[1-9]|1[0-2])")))
        val calendar = service.cheatDays(user.accountId, YearMonth.parse(month), user.validUntil)
        return ok(CheatDayMonth(month, calendar.days.map { it.dto() }, calendar.limit, calendar.remaining))
    }

    override fun createCheatDay(idempotencyKey: UUID, createCheatDayInput: CreateCheatDayInput): ResponseEntity<CheatDay> {
        val user = principal()
        val day = service.createCheatDay(user.accountId, commandKey(idempotencyKey), createCheatDayInput.localDate, user.validUntil)
        return ResponseEntity.created(URI.create("/v1/me/cheat-days/${day.id}")).cacheControl(CacheControl.noStore()).body(day.dto())
    }

    private fun cheatDayId(id: UUID): UUID {
        val path = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE) as? Map<*, *>
        ensure(id.toString().equals(path?.get("id") as? String, ignoreCase = true))
        return id
    }

    override fun moveCheatDay(id: UUID, idempotencyKey: UUID, moveCheatDayInput: MoveCheatDayInput): ResponseEntity<CheatDay> {
        val user = principal()
        return ok(service.moveCheatDay(user.accountId, commandKey(idempotencyKey), cheatDayId(id),
            moveCheatDayInput.targetDate, moveCheatDayInput.expectedRevision, user.validUntil).dto())
    }

    override fun deleteCheatDay(id: UUID, idempotencyKey: UUID, expectedRevision: Long): ResponseEntity<Unit> {
        val user = principal()
        ensure(request.getParameterValues("expectedRevision")?.singleOrNull() == expectedRevision.toString())
        service.deleteCheatDay(user.accountId, commandKey(idempotencyKey), cheatDayId(id), expectedRevision, user.validUntil)
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build()
    }
}
fun com.cookie.user.domain.Profile.dto()=ProfileDto(sex?.name?.let(com.cookie.user.generated.model.Sex::forValue),birthDate,heightCm?.toDouble(),
    activityLevel?.name?.let(com.cookie.user.generated.model.ActivityLevel::forValue),timezone,ProfileDto.Locale.forValue(locale),
    dietPreferences.map { com.cookie.user.generated.model.DietType.forValue(it.name) }.toSet(),allergies.map { com.cookie.user.generated.model.Allergen.forValue(it.name) }.toSet(),onboardingCompleted,version,userId)
fun com.cookie.user.domain.HydrationGoal.dto()=WaterDto(id,effectiveFrom,revision,targetMl)
private fun CheatDayRecord.dto() = CheatDay(id, localDate, revision)
