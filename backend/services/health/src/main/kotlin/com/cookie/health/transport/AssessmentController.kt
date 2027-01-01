package com.cookie.health.transport

import com.cookie.health.HealthFailure
import com.cookie.health.generated.api.HealthApi
import com.cookie.health.generated.model.*
import com.cookie.health.persistence.HealthGoals
import com.cookie.health.persistence.HealthImports
import com.cookie.health.persistence.HealthMeasurements
import com.cookie.health.security.IdentityTokens
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import tools.jackson.databind.ObjectMapper
import java.time.LocalDate
import tools.jackson.databind.JsonNode
import java.util.UUID

@Controller
class AssessmentController(
    private val goals: HealthGoals,
    private val tokens: IdentityTokens,
    private val request: HttpServletRequest,
    private val mapper: ObjectMapper,
    private val measurements: HealthMeasurements,
    private val imports: HealthImports,
) : HealthApi {
    override fun calculateNutritionAssessment(healthAssessmentInput: HealthAssessmentInput): ResponseEntity<HealthAssessmentPreview> {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(goals.preview(account(), healthAssessmentInput))
    }

    override fun acceptHealthGoal(idempotencyKey: UUID, healthGoalAcceptance: HealthGoalAcceptance): ResponseEntity<HealthGoalState> =
        respond(goals.accept(account(), idempotencyKey, healthGoalAcceptance))

    override fun getHealthGoals(): ResponseEntity<HealthGoalState> = respond(goals.current(account()))

    override fun setHealthWaterGoal(idempotencyKey: UUID, healthWaterCommand: HealthWaterCommand): ResponseEntity<HealthGoalState> =
        respond(goals.water(account(), idempotencyKey, healthWaterCommand))

    override fun listHealthGoals(before: Long?, limit: Int): ResponseEntity<HealthGoalHistory> =
        respond(goals.history(account(), before, limit))

    override fun confirmHealthWeight(idempotencyKey: UUID, weightId: UUID,
                                     healthWeightConfirmation: HealthWeightConfirmation): ResponseEntity<HealthWeight> =
        respond(measurements.confirm(account(), weightId, healthWeightConfirmation.version, idempotencyKey,
            healthWeightConfirmation.unintentionalLoss))

    override fun addWeightMeasurement(idempotencyKey: UUID, healthWeightInput: HealthWeightInput): ResponseEntity<HealthWeight> =
        respond(measurements.addManual(account(), idempotencyKey, healthWeightInput.valueKg,
            healthWeightInput.measuredAt, healthWeightInput.measurementOffsetMinutes), 201)

    override fun updateWeightMeasurement(weightId: UUID, ifMatch: Long, idempotencyKey: UUID,
                                         healthWeightPatch: HealthWeightPatch): ResponseEntity<HealthWeight> =
        respond(measurements.editManual(account(), weightId, ifMatch, idempotencyKey, healthWeightPatch.valueKg,
            healthWeightPatch.measuredAt, healthWeightPatch.measurementOffsetMinutes))

    override fun deleteWeightMeasurement(weightId: UUID, ifMatch: Long, idempotencyKey: UUID): ResponseEntity<Unit> {
        measurements.deleteManual(account(), weightId, ifMatch, idempotencyKey)
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build()
    }

    override fun listWeightMeasurements(from: LocalDate?, to: LocalDate?, timezone: String?, cursor: String?, limit: Int): ResponseEntity<HealthWeightPage> =
        respond(measurements.page(account(), from, to, timezone, cursor, limit))

    override fun registerHealthConnection(idempotencyKey: UUID, healthConnectionInput: HealthConnectionInput): ResponseEntity<HealthConnection> =
        respond(imports.register(account(), idempotencyKey, healthConnectionInput.platform.value, healthConnectionInput.timezone), 201)

    override fun listHealthConnections(): ResponseEntity<HealthConnections> = respond(imports.list(account()))

    override fun resumeHealthConnection(connectionId: UUID, ifMatch: Long, idempotencyKey: UUID): ResponseEntity<HealthConnection> =
        respond(imports.changeConnection(account(), connectionId, ifMatch, idempotencyKey, resume = true))

    override fun disconnectHealthConnection(connectionId: UUID, ifMatch: Long, idempotencyKey: UUID): ResponseEntity<HealthConnection> =
        respond(imports.changeConnection(account(), connectionId, ifMatch, idempotencyKey, resume = false))

    override fun importHealthBatch(connectionId: UUID, idempotencyKey: UUID, healthBatch: HealthBatch): ResponseEntity<HealthBatchResult> =
        respond(imports.applyBatch(account(), connectionId, idempotencyKey, request.getAttribute(ImportBodyAdvice.BODY) as JsonNode))

    override fun schedulePrimaryHealthConnection(idempotencyKey: UUID, healthPrimaryInput: HealthPrimaryInput): ResponseEntity<HealthPrimary> =
        respond(imports.setPrimary(account(), idempotencyKey, healthPrimaryInput.connectionId, healthPrimaryInput.revision, healthPrimaryInput.timezone))

    override fun purgeHealthConnection(connectionId: UUID, ifMatch: Long, idempotencyKey: UUID): ResponseEntity<HealthPurge> =
        respond(imports.startPurge(account(), connectionId, idempotencyKey, ifMatch), 202)

    override fun getHealthPurge(connectionId: UUID, purgeId: UUID): ResponseEntity<HealthPurge> =
        respond(imports.purge(account(), connectionId, purgeId))

    private inline fun <reified T : Any> respond(node: JsonNode, status: Int = 200): ResponseEntity<T> =
        ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(mapper.treeToValue(node, T::class.java))

    private fun account(): UUID {
        val headers = request.getHeaders("Authorization").toList()
        if (headers.size != 1 || !headers.single().startsWith("Bearer ", ignoreCase = true)) {
            throw HealthFailure("INVALID_ACCESS_TOKEN", 401)
        }
        return tokens.verify(headers.single().substring(7))
    }

}
