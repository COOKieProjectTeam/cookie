package com.cookie.identity.security

import com.cookie.identity.application.IdentityUnavailableException
import com.cookie.identity.application.ports.AuthenticatorSecrets
import com.cookie.identity.application.ports.PendingAuthenticator
import com.cookie.identity.application.ports.SecondFactorRequiredException
import org.bouncycastle.util.encoders.Base32
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class TotpAuthenticatorSecrets(
    private val random: SecureRandom,
    configuredKey: String,
    rateLimitKey: String,
    local: Boolean,
) : AuthenticatorSecrets {
    private val key: SecretKeySpec? = when {
        configuredKey.isEmpty() && local -> SecretKeySpec(
            sha256("Ritoma local dev/test authenticator key v1"),
            "AES",
        )
        configuredKey.isEmpty() -> null
        else -> {
            require(configuredKey != rateLimitKey) { "Identity requires a separate two-factor encryption key" }
            require(ENCODED_KEY.matches(configuredKey)) { "Invalid two-factor encryption key format" }
            val decoded = Base64.getUrlDecoder().decode(configuredKey)
            try {
                require(Base64.getUrlEncoder().withoutPadding().encodeToString(decoded) == configuredKey) {
                    "Non-canonical two-factor encryption key"
                }
                SecretKeySpec(decoded, "AES")
            } finally {
                decoded.fill(0)
            }
        }
    }

    override fun issue(accountId: UUID): PendingAuthenticator {
        val seed = ByteArray(20).also(random::nextBytes)
        try {
            val nonce = ByteArray(NONCE_SIZE).also(random::nextBytes)
            val ciphertext = cipher(Cipher.ENCRYPT_MODE, nonce, accountId).doFinal(seed)
            return PendingAuthenticator(nonce + ciphertext, Base32.toBase32String(seed))
        } finally {
            seed.fill(0)
        }
    }

    override fun verifyStep(accountId: UUID, encrypted: ByteArray, code: String, now: Instant, after: Long): Long {
        if (!TOTP.matches(code)) throw SecondFactorRequiredException()
        val seed = try {
            cipher(Cipher.DECRYPT_MODE, encrypted.copyOf(NONCE_SIZE), accountId)
                .doFinal(encrypted, NONCE_SIZE, encrypted.size - NONCE_SIZE)
        } catch (_: GeneralSecurityException) {
            throw IdentityUnavailableException("Cannot decrypt authenticator seed")
        }
        try {
            val current = now.epochSecond / 30
            val presented = code.toByteArray(Charsets.US_ASCII)
            var accepted: Long? = null
            for (step in (current - 1)..(current + 1)) {
                val expected = totp(seed, step).toByteArray(Charsets.US_ASCII)
                if (MessageDigest.isEqual(presented, expected)) accepted = step
            }
            return accepted?.takeIf { it > after } ?: throw SecondFactorRequiredException()
        } finally {
            seed.fill(0)
        }
    }

    override fun newRecoveryCode(): String = HexFormat.of().formatHex(ByteArray(16).also(random::nextBytes))

    override fun recoveryVerifier(code: String): ByteArray {
        requireKey()
        // 128 bits of uniform randomness per code, unrelated to the user's password.
        return sha256(code.lowercase())
    }

    private fun cipher(mode: Int, nonce: ByteArray, accountId: UUID): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, requireKey(), GCMParameterSpec(128, nonce))
            updateAAD("cookie.identity.totp.v1:$accountId".toByteArray(Charsets.US_ASCII))
        }

    private fun requireKey(): SecretKeySpec = key
        ?: throw IdentityUnavailableException("Authenticator key unavailable")

    private companion object {
        const val NONCE_SIZE = 12
        val ENCODED_KEY = Regex("[A-Za-z0-9_-]{43}")
        val TOTP = Regex("[0-9]{6}")

        fun sha256(value: String): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.US_ASCII))
    }
}

/** RFC 6238, default interoperable profile (HMAC-SHA1, 6 digits, 30-second steps). */
internal fun totp(seed: ByteArray, step: Long): String {
    val mac = Mac.getInstance("HmacSHA1")
    mac.init(SecretKeySpec(seed, "HmacSHA1"))
    val digest = mac.doFinal(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(step).array())
    val offset = digest.last().toInt() and 15
    val truncated = ByteBuffer.wrap(digest, offset, Int.SIZE_BYTES).int and Int.MAX_VALUE
    return (truncated % 1_000_000).toString().padStart(6, '0')
}
