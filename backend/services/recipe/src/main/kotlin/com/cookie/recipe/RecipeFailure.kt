package com.cookie.recipe

class RecipeFailure(
    val code: String,
    val status: Int = 400,
    val details: Map<String, String> = emptyMap(),
    val retryAfterSeconds: Long? = null,
) : RuntimeException(code)
