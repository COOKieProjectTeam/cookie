package com.cookie.web_bff.http

import com.cookie.web_bff.generated.browser.model.BrowserSessionRevocation
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer
import org.springframework.stereotype.Component
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.cfg.CoercionAction
import tools.jackson.databind.cfg.CoercionInputShape
import tools.jackson.databind.json.JsonMapper

@Component
class BrowserJson : JsonMapperBuilderCustomizer {
    override fun customize(builder: JsonMapper.Builder) {
        builder.addMixIn(BrowserSessionRevocation::class.java, RevocationMixin::class.java)
        builder.enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .withCoercionConfig(tools.jackson.databind.type.LogicalType.Boolean) {
                it.setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                it.setCoercion(CoercionInputShape.String, CoercionAction.Fail)
                it.setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
            }
            .withCoercionConfig(tools.jackson.databind.type.LogicalType.Integer) {
                it.setCoercion(CoercionInputShape.String, CoercionAction.Fail)
                it.setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
            }
            .withCoercionConfig(String::class.java) {
                it.setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail)
                it.setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                it.setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
            }
    }

    // The generated model skips explicit null. As in Identity, only omission
    // permits an absent flag, and false explicitly selects a single session.
    private class RevocationMixin {
        @field:JsonSetter(nulls = Nulls.SET)
        @field:JsonDeserialize(using = RevokeAllDeserializer::class)
        val all: Boolean? = null
    }

    private class RevokeAllDeserializer : ValueDeserializer<Boolean>() {
        override fun getAbsentValue(context: DeserializationContext): Any? = null
        override fun getNullValue(context: DeserializationContext): Boolean =
            context.reportInputMismatch(Boolean::class.java, "Expected a boolean for all")

        override fun deserialize(parser: JsonParser, context: DeserializationContext): Boolean = when {
            parser.hasToken(JsonToken.VALUE_TRUE) -> true
            parser.hasToken(JsonToken.VALUE_FALSE) -> false
            else -> getNullValue(context)
        }
    }
}
