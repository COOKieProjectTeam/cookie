package com.cookie.identity.transport

import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer
import org.springframework.stereotype.Component
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.cfg.CoercionAction
import tools.jackson.databind.cfg.CoercionInputShape
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.type.LogicalType
import java.util.UUID

/** Enforce the public string and UUID wire types before binding generated DTOs. */
@Component
class IdentityJsonConfiguration : JsonMapperBuilderCustomizer {
    override fun customize(builder: JsonMapper.Builder) {
        builder.withCoercionConfig(LogicalType.Textual) { config ->
            config.setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
            config.setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
            config.setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail)
        }
        builder.addModule(SimpleModule().addDeserializer(UUID::class.java, TextUuidDeserializer))
    }

    private object TextUuidDeserializer : ValueDeserializer<UUID>() {
        override fun deserialize(parser: JsonParser, context: DeserializationContext): UUID {
            if (parser.hasToken(JsonToken.VALUE_STRING)) {
                val text = parser.string
                val uuid = try {
                    UUID.fromString(text)
                } catch (_: IllegalArgumentException) {
                    null
                }
                if (uuid != null && uuid.toString().equals(text, ignoreCase = true)) return uuid
            }
            return context.reportInputMismatch(UUID::class.java, "Expected a UUID string")
        }
    }
}
