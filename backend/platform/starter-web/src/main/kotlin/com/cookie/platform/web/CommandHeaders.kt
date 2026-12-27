package com.cookie.platform.web

import jakarta.servlet.http.HttpServletRequest
import java.util.UUID

/** Check the raw values before Spring's UUID conversion can hide a second command key. */
fun HttpServletRequest.validateCommandKey() {
    val values = getHeaders("Idempotency-Key").toList()
    if (values.isEmpty()) return // Required headers are declared in the generated endpoint.
    val value = values.singleOrNull() ?: throw IllegalArgumentException("Ambiguous command key")
    require(UUID.fromString(value).toString().equals(value, ignoreCase = true))
}
