package com.cookie.recipe

import com.cookie.recipe.config.RecipeProperties
import com.cookie.recipe.operator.EditorialSchema
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.json.JsonMapper

class EditorialPhotoTest {
    @Test
    fun onlyV2DraftsCanUsePermanentHttpsPhotosFromAnApprovedHost() {
        val mapper = JsonMapper.builder().build()
        val initial = EditorialSchema(mapper)
        val schema = EditorialSchema(mapper, RecipeProperties().apply { photoHosts = setOf("photos.example.test") })
        val draft = mapper.createObjectNode().put("formatVersion",2).put("editorialKey","rice")
        initial.validate(draft)
        check("photoUrl" !in initial.missing(draft))
        draft.put("photoUrl","https://photos.example.test/rice.webp")
        assertThrows<IllegalArgumentException> { initial.validate(draft) }
        schema.validate(draft)
        assertThrows<IllegalArgumentException> { schema.validate(draft.put("formatVersion",1)) }
        draft.put("formatVersion",2)
        for (invalid in listOf(
            "http://photos.example.test/rice.webp", "https://photos.example.test.invalid/rice.webp",
            "https://user@photos.example.test/rice.webp", "https://photos.example.test:8080/rice.webp",
            "https://photos.example.test/rice.webp?token=temporary", "https://photos.example.test/rice.webp#part",
            "https://photos.example.test/", "/rice.webp",
        )) assertThrows<IllegalArgumentException> { schema.validate(draft.put("photoUrl",invalid)) }
    }
}
