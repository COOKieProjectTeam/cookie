package com.cookie.recipe.domain

import org.junit.jupiter.api.Test
import java.util.UUID

class RecipeAccessPolicyTest {
    @Test fun freeAndPaid() {
        val selection = Selection(UUID.randomUUID(),1,UUID.randomUUID())
        val changed = selection.copy(excludedLineIds=listOf(UUID.randomUUID()))
        check(!RecipeAccessPolicy.forCard("STANDARD",false,false).allows(true,selection))
        val author = RecipeAccessPolicy.forCard("BUILDER",false,false)
        check(author.allows(true,selection) && !author.allows(false,selection) && !author.allows(true,changed))
        check(RecipeAccessPolicy.forCard("STANDARD",false,true).allows(false,changed))
        check(RecipeAccessPolicy.forCard("STANDARD",true,false).allows(true,changed))
    }
}
