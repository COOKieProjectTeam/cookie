package com.cookie.web_bff.session

import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

class LoginDenied : RuntimeException()
class SessionUnavailable(val retryAfterSeconds: Long = 2L) : RuntimeException()

// No data class: generated toString must never print bearer material.
class Credentials(
    val access: String,
    val refresh: String,
    accessSeconds: Long,
    val refreshSeconds: Long,
) {
    init {
        require(access.isNotEmpty() && refresh.isNotEmpty())
        require(accessSeconds > 0 && refreshSeconds >= 0)
    }

    // Identity issues a fixed access TTL even in the final seconds of a refresh family.
    // Zero remaining seconds is a valid, terminal response.
    val accessSeconds = minOf(accessSeconds, refreshSeconds)
}

/**
 * Calls must finish before the 15 s worker lease. Adapters map ambiguous failures and
 * retryable responses to SessionUnavailable; only a terminal rejection is LoginDenied.
 * Logout is idempotent and accepts a predecessor from the same refresh family.
 */
interface IdentitySessions {
    fun login(email: String, password: String): Credentials
    fun refresh(token: String, key: UUID): Credentials
    fun logout(token: String)
}

internal class DemoIdentity(private val password: String, private val secrets: SessionSecrets) : IdentitySessions {
    override fun login(email: String, password: String): Credentials {
        if (this.password.isBlank() || email != "demo@example.invalid" ||
            !MessageDigest.isEqual(this.password.toByteArray(), password.toByteArray())
        ) throw LoginDenied()
        return Credentials(randomId(), randomId(), 300, 28_800)
    }

    override fun refresh(token: String, key: UUID): Credentials {
        if (password.isBlank()) throw LoginDenied()
        // The local fixture has no external accounts or resources. Exact retries are reproducible.
        val next = Base64.getUrlEncoder().withoutPadding().encodeToString(secrets.demoKey.mac("$token/$key"))
        return Credentials(randomId(), next, 300, 28_800)
    }

    override fun logout(token: String) = Unit
}
