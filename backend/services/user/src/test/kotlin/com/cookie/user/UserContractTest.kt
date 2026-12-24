package com.cookie.user

import com.cookie.user.domain.ProfileChange
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.File
import java.math.BigDecimal

class UserContractTest {
    private val contract = File(requireNotNull(System.getProperty("cookie.test.user-contract")))
        .inputStream().use { Yaml().load<Map<String, Any>>(it) }

    @Test fun `all User operations declare deletion and dependency failures and bounded bodies`() {
        val paths = contract.getValue("paths") as Map<*, *>
        for (path in paths.values) for (op in (path as Map<*, *>).values.filterIsInstance<Map<*, *>>()) {
            val responses = op["responses"] as? Map<*, *> ?: continue
            val required = listOf("400", "401", "403", "503") + if ("requestBody" in op) listOf("413") else emptyList()
            for (status in required) {
                val error = responses[status] as? Map<*, *>
                assertThat(error?.get("content").toString()).describedAs("$status for ${op["operationId"]}").contains("UserError")
                if (status == "503") assertThat(error?.get("headers").toString()).contains("Retry-After")
            }
        }
    }

    private fun property(schema: String, name: String): Map<*, *> {
        val components = contract.getValue("components") as Map<*, *>
        val schemas = components["schemas"] as Map<*, *>
        val properties = (schemas[schema] as Map<*, *>)["properties"] as Map<*, *>
        return properties[name] as Map<*, *>
    }

    @Test fun `operator filters and publish grants match the User descriptor`() {
        val mapper = JsonMapper.builder().build()
        val descriptor = File(System.getProperty("cookie.test.user-descriptor")).inputStream()
            .use { Yaml().load<Map<String, Any>>(it) }
        val messaging = mapper.valueToTree<JsonNode>(descriptor).path("messaging")
        fun subjects(direction: String) = messaging.path(direction).toList().map {
            "cookie.events.${it.path("type").asString()}.v${it.path("version").asInt()}"
        }
        val directory = File(System.getProperty("cookie.test.broker-config"))
        val consumer = mapper.readTree(directory.resolve("user-consumer.json"))
        val permissions = mapper.readTree(directory.resolve("user-nats-permissions.json"))
        assertThat(consumer.path("filter_subjects").toList().map { it.asString() })
            .containsExactlyInAnyOrderElementsOf(subjects("consumes"))
        val durable = consumer.path("durable_name").asString()
        val grants = subjects("publishes") + listOf("\$JS.API.CONSUMER.INFO.COOKIE_EVENTS.$durable",
            "\$JS.API.CONSUMER.MSG.NEXT.COOKIE_EVENTS.$durable", "\$JS.ACK.COOKIE_EVENTS.$durable.>",
            "\$JS.ACK.*.*.COOKIE_EVENTS.$durable.>")
        assertThat(permissions.path("publish").path("allow").toList().map { it.asString() })
            .containsExactlyInAnyOrderElementsOf(grants)
        assertThat(permissions.path("subscribe").path("allow").toList().map { it.asString() })
            .containsExactly("_INBOX.cookie.user.>")
    }

    @Test fun `conflicts do not advertise an unreachable activation retry`() {
        val paths = contract.getValue("paths") as Map<*, *>
        for (path in paths.values) for (operation in (path as Map<*, *>).values.filterIsInstance<Map<*, *>>()) {
            val responses = operation["responses"] as? Map<*, *> ?: continue
            val conflict = responses["409"] as? Map<*, *> ?: continue
            assertThat(conflict["description"].toString()).doesNotContain("activation")
            assertThat((conflict["headers"] as? Map<*, *>)?.keys.orEmpty()).doesNotContain("Retry-After")
        }
    }

    @Test fun `profile locale schemas accept exactly the supported domain locales`() {
        for (locale in listOf("ru", "en", "de", "en-US", "")) {
            val domainAccepts = runCatching { ProfileChange(1, locale = locale).validate() }.isSuccess
            for (schema in listOf("Profile", "ProfilePatch")) {
                val allowed = property(schema, "locale")["enum"] as? List<*>
                assertThat(allowed == null || locale in allowed)
                    .describedAs("%s.locale accepts %s", schema, locale).isEqualTo(domainAccepts)
            }
        }
    }

    @Test fun `profile height schemas enforce domain range and exact cents`() {
        for (text in listOf("29.99", "30", "175.50", "175.500", "175.501", "300", "300.01")) {
            val value = BigDecimal(text)
            val domainAccepts = runCatching { ProfileChange(1, heightCm = value).validate() }.isSuccess
            for (schema in listOf("Profile", "ProfilePatch")) {
                assertThat(acceptsNumber(property(schema, "heightCm"), value))
                    .describedAs("%s.heightCm accepts %s", schema, text).isEqualTo(domainAccepts)
            }
        }
    }

    @Test fun `calorie goals require acceptance and cheat day accepts no numbers`() {
        val paths = contract.getValue("paths") as Map<*, *>
        assertThat((paths["/me/goals/current"] as Map<*, *>).keys).doesNotContain("put")
        assertThat((paths["/me/goals/acceptances"] as Map<*, *>).keys).contains("post")
        assertThat((paths["/me/cheat-days"] as Map<*, *>).keys).contains("get", "post")
        assertThat((paths["/me/cheat-days/{id}"] as Map<*, *>).keys).contains("patch", "delete")
        assertThat(paths.keys).noneMatch { it.toString().startsWith("/me/goals/overrides") }
        val schemas = (contract.getValue("components") as Map<*, *>)["schemas"] as Map<*, *>
        val create = schemas["CreateCheatDayInput"] as Map<*, *>
        assertThat((create["properties"] as Map<*, *>).keys).containsExactly("localDate")
        assertThat(create["additionalProperties"]).isEqualTo(false)
        assertThat(property("CheatDayMonth", "limit")["minimum"]).isEqualTo(3)
        assertThat(property("CheatDayMonth", "limit")["maximum"]).isEqualTo(3)
        assertThat(property("CheatDayMonth", "remaining")["minimum"]).isEqualTo(0)
        assertThat(property("CheatDayMonth", "remaining")["maximum"]).isEqualTo(3)
        assertThat(property("CheatDayMonth", "days")["maxItems"]).isEqualTo(3)
        assertThat(property("HealthAssessmentInput", "currentWeightKg")["multipleOf"].toString()).isEqualTo("0.01")
    }

    // Evaluate only the numeric keywords under test; full OpenAPI validation runs in check.
    private fun acceptsNumber(schema: Map<*, *>, value: BigDecimal): Boolean {
        fun decimal(key: String) = schema[key]?.toString()?.let(::BigDecimal)
        return (decimal("minimum")?.let { value >= it } ?: true) &&
            (decimal("maximum")?.let { value <= it } ?: true) &&
            (decimal("multipleOf")?.let { value.remainder(it).signum() == 0 } ?: true)
    }
}
