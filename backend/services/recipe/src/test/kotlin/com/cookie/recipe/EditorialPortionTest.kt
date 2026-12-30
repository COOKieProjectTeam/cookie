package com.cookie.recipe

import com.cookie.recipe.operator.EditorialSchema
import java.nio.file.Path
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

class EditorialPortionTest {
    @Test
    fun onlyV2CanPinAnExactGridAndLegacyDocumentsStillValidate() {
        val mapper = JsonMapper.builder().findAndAddModules().build()
        val schema = EditorialSchema(mapper)
        val doc = mapper.readTree(Path.of("examples/planning-standard.json").toFile()) as ObjectNode
        schema.validate(doc)
        doc.remove("planningProfiles")
        val variant = doc.rows("variants").single() as ObjectNode
        val policy = variant.path("portionPolicy") as ObjectNode
        assertThrows<IllegalArgumentException> { schema.validate(doc.put("formatVersion",1)) }
        doc.put("formatVersion",2)
        policy.put("version",2)
        assertThrows<IllegalArgumentException> { schema.validate(doc) }
        policy.put("version",1)
        (policy.path("planning") as ObjectNode).put("step","0.25")
        assertThrows<IllegalArgumentException> { schema.validate(doc) }
        variant.remove("portionPolicy")
        schema.validate(doc)
        schema.validate(doc.put("formatVersion",1))
    }
}
