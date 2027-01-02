package com.cookie.health.transport

import com.cookie.health.HealthFailure
import com.cookie.health.generated.model.HealthGoalAcceptance
import com.cookie.health.generated.model.HealthWaterCommand
import com.cookie.health.generated.model.HealthWeightConfirmation
import com.cookie.health.generated.model.HealthAssessmentInput
import com.cookie.health.generated.model.HealthBatch
import com.cookie.health.generated.model.HealthWeightInput
import com.cookie.health.generated.model.HealthWeightPatch
import jakarta.servlet.http.HttpServletRequest
import org.springframework.core.MethodParameter
import org.springframework.http.HttpInputMessage
import org.springframework.http.converter.HttpMessageConverter
import org.springframework.web.bind.annotation.ControllerAdvice
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter
import tools.jackson.databind.ObjectMapper
import java.io.ByteArrayInputStream
import java.lang.reflect.Type

/** Validate the wire shape and retain the original batch for item checks and idempotent replay. */
@ControllerAdvice(assignableTypes = [AssessmentController::class])
class ImportBodyAdvice(private val mapper: ObjectMapper, private val request: HttpServletRequest) : RequestBodyAdviceAdapter() {
    override fun supports(parameter: MethodParameter, targetType: Type,
                          converterType: Class<out HttpMessageConverter<*>>): Boolean =
        parameter.parameterType in setOf(HealthBatch::class.java, HealthGoalAcceptance::class.java,
            HealthWaterCommand::class.java, HealthWeightConfirmation::class.java, HealthAssessmentInput::class.java,
            HealthWeightInput::class.java, HealthWeightPatch::class.java)

    override fun beforeBodyRead(inputMessage: HttpInputMessage, parameter: MethodParameter, targetType: Type,
                                converterType: Class<out HttpMessageConverter<*>>): HttpInputMessage {
        val bytes = inputMessage.body.readNBytes(262145)
        if (bytes.size > 262144) throw HealthFailure("BODY_TOO_LARGE", 413)
        val parsed = try { mapper.readTree(bytes) } catch (_: Exception) { throw HealthFailure("INVALID_REQUEST", 400) }
        val model = parameter.parameterType
        fun invalid(): Nothing = throw HealthFailure("INVALID_REQUEST", 400)
        if (parsed == null || !parsed.isObject) invalid()
        fun tools.jackson.databind.JsonNode.integer(field: String, optional: Boolean = false) {
            val value = path(field)
            if (optional && (value.isMissingNode || value.isNull)) return
            if (!value.isIntegralNumber || !value.canConvertToLong()) invalid()
        }
        if (model == HealthAssessmentInput::class.java || model == HealthGoalAcceptance::class.java) {
            val input = if (model == HealthGoalAcceptance::class.java) {
                if (!parsed.path("acceptWithoutNumbers").isBoolean) invalid()
                parsed.path("input")
            } else parsed
            if (!input.path("individualApproach").isBoolean || !input.path("weeklyChangeKg").isNumber) invalid()
            input.integer("goalRevision")
            input.integer("profileVersion")
            input.integer("measurementOffsetMinutes", true)
            input.integer("waterMl", true)
            if (input.hasNonNull("unintentionalLoss") && !input.path("unintentionalLoss").isBoolean) invalid()
            for (name in listOf("currentWeightKg", "targetWeightKg"))
                if (input.hasNonNull(name) && !input.path(name).isNumber) invalid()
            for (band in input.path("manual").properties()) {
                for (field in listOf("low", "center", "high"))
                    if (band.value.hasNonNull(field) && !band.value.path(field).isNumber) invalid()
            }
        } else if (model == HealthWaterCommand::class.java) {
            parsed.integer("hydrationRevision")
            parsed.integer("targetMl", true)
        } else if (model == HealthWeightConfirmation::class.java) {
            parsed.integer("version")
            if (parsed.hasNonNull("unintentionalLoss") && !parsed.path("unintentionalLoss").isBoolean) invalid()
        } else if (model in setOf(HealthWeightInput::class.java, HealthWeightPatch::class.java)) {
            val offset = parsed.path("measurementOffsetMinutes")
            val required = model == HealthWeightInput::class.java || parsed.has("measuredAt") || parsed.has("measurementOffsetMinutes")
            if (required && (!offset.isIntegralNumber || !offset.canConvertToInt() || offset.intValue() !in -1080..1080)) {
                throw HealthFailure("INVALID_REQUEST", 400, "measurementOffsetMinutes")
            }
        } else if (parsed.properties().map { it.key }.toSet() != setOf("generation", "seq", "items") ||
            listOf("generation", "seq").any { !parsed.path(it).isIntegralNumber || !parsed.path(it).canConvertToLong() }) {
            throw HealthFailure("INVALID_REQUEST", 400)
        }
        if (parameter.parameterType == HealthBatch::class.java) request.setAttribute(BODY, parsed)
        return object : HttpInputMessage {
            override fun getHeaders() = inputMessage.headers
            override fun getBody() = ByteArrayInputStream(bytes)
        }
    }

    companion object { const val BODY = "cookie.health.import-body" }
}
