package com.cookie.recipe.application

import java.time.Instant
import java.util.UUID

data class RecipeEntitlements(val verifiedUntil: Instant? = null) {
    fun pro(at: Instant) = verifiedUntil?.isAfter(at) == true
}

fun interface EntitlementProvider {
    fun resolve(accountId: UUID, at: Instant): RecipeEntitlements
}
