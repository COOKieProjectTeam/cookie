package com.cookie.user.transport

import com.cookie.user.domain.invalid
import com.cookie.user.domain.ProfileChange
import tools.jackson.databind.DeserializationFeature
import com.cookie.contracts.assessment.AssessmentWire
import org.springframework.core.MethodParameter
import org.springframework.http.HttpInputMessage
import org.springframework.http.converter.HttpMessageConverter
import org.springframework.web.bind.annotation.ControllerAdvice
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter
import tools.jackson.databind.ObjectMapper
import java.io.ByteArrayInputStream
import java.lang.reflect.Type

/** Bound and validate JSON before generated DTO binding can coerce scalar types. */
@ControllerAdvice
class UserBodyAdvice(mapper:ObjectMapper):RequestBodyAdviceAdapter() {
    private val reader = mapper.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)

    override fun supports(parameter:MethodParameter,targetType:Type,converterType:Class<out HttpMessageConverter<*>>)=
        parameter.containingClass in setOf(ProfileController::class.java, IngredientExclusionsController::class.java,
            com.cookie.user.internalapi.UserPlanningController::class.java)
    override fun beforeBodyRead(inputMessage:HttpInputMessage,parameter:MethodParameter,targetType:Type,
                                converterType:Class<out HttpMessageConverter<*>>):HttpInputMessage {
        val bytes=inputMessage.body.readNBytes(16385)
        if(bytes.size>16384) invalid()
        val tree=try { reader.readTree(bytes) } catch (_:Exception) { invalid() }
        if(tree==null || !tree.isObject) invalid()
        val permitted=when(parameter.method?.name) {
            "updateIngredientExclusions" -> setOf("expectedRevision","excludedIngredientIds")
            "getHealthProfile" -> setOf("accountId","includeHistory","afterRevision")
            "getUserPlanningContext" -> setOf("accountId","weekStart","weekEnd")
            "getScheduledUserPlanningContext" -> setOf("accountId","weekStart","weekEnd","jobId","cycleId")
            "getPlanningCalendarContext" -> setOf("accountId","subscriptionPeriodId")
            "updateProfile" -> setOf("version","sex","birthDate","heightCm","activityLevel","timezone","locale","dietPreferences","allergies")
            "completeOnboarding", "acceptNutritionAssessment" -> setOf("receipt","input")
            "moveCheatDay" -> setOf("targetDate","expectedRevision")
            "createCheatDay" -> setOf("localDate")
            "setHydrationGoal" -> setOf("targetMl")
            else -> emptySet()
        }
        tree.properties().forEach { (name,v) ->
            if(name !in permitted) invalid()
            if(v.isNull) invalid()
            val valid=when(name) {
                "excludedIngredientIds" -> v.isArray && v.size()<=256 && v.all { it.isString &&
                    runCatching { java.util.UUID.fromString(it.stringValue()).toString()==it.stringValue() }.getOrDefault(false)
                } && v.toList().distinct().size==v.size()
                "receipt" -> v.isString && v.stringValue().length in 1..AssessmentWire.MAX_RECEIPT_LENGTH
                "input" -> AssessmentWire.validInput(v)
                "version","expectedRevision","targetMl" -> v.isIntegralNumber && v.canConvertToLong()
                "heightCm" -> v.isNumber && ProfileChange.validHeight(v.decimalValue())
                "afterRevision" -> v.isIntegralNumber && v.canConvertToLong() && v.longValue() >= 0
                "includeHistory" -> v.isBoolean
                "birthDate","localDate","targetDate" -> v.isString && v.stringValue().matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}"))
                "dietPreferences","allergies" -> v.isArray && v.size()<=20 && v.all { it.isString } && v.toList().map { it.stringValue() }.distinct().size==v.size()
                else -> v.isString && v.stringValue().length<=100
            }
            if(!valid) invalid()
        }
        return object:HttpInputMessage {
            override fun getHeaders()=inputMessage.headers
            override fun getBody()=ByteArrayInputStream(bytes)
        }
    }
}
