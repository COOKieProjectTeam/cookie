package com.cookie.recipe

class RecipeFailure(val code: String, val status: Int = 400, val details: Map<String, String> = emptyMap()) :
    RuntimeException(code)
