package com.cookie.health

import com.cookie.health.generated.model.HealthPrimaryInput
import com.cookie.health.transport.AssessmentController
import com.cookie.health.transport.ImportBodyAdvice
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.core.MethodParameter
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter
import org.springframework.mock.http.MockHttpInputMessage
import org.springframework.mock.web.MockHttpServletRequest
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

class HealthRequestTest {
    @Test
    fun explicitNullIsNotAnOmittedPrimaryTimezone() {
        val method = AssessmentController::class.java.getMethod("schedulePrimaryHealthConnection",
            UUID::class.java, HealthPrimaryInput::class.java)
        val param = MethodParameter(method, 1)
        val advice = ImportBodyAdvice(JsonMapper.builder().build(), MockHttpServletRequest())
        fun validate(timezone: String) {
            if (!advice.supports(param, param.parameterType, JacksonJsonHttpMessageConverter::class.java)) return
            val json = """{"connectionId":"${UUID.randomUUID()}","revision":1$timezone}"""
            advice.beforeBodyRead(MockHttpInputMessage(json.toByteArray()), param, param.parameterType,
                JacksonJsonHttpMessageConverter::class.java)
        }
        validate("")
        assertThatThrownBy { validate(""","timezone":null""") }.hasMessage("INVALID_REQUEST")
    }
}
