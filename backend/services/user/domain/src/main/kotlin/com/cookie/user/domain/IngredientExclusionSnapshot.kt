package com.cookie.user.domain

import java.util.UUID

/** The same hard exclusions apply to manual recipe selection and planning. */
data class IngredientExclusionSnapshot(val planningRevision: Long, val excludedIngredientIds: List<UUID>)
