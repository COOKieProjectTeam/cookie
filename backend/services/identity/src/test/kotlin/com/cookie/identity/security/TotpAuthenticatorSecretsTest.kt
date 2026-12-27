package com.cookie.identity.security

import com.cookie.identity.application.IdentityUnavailableException
import com.cookie.identity.application.ports.SecondFactorRequiredException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.bouncycastle.util.encoders.Base32
import org.junit.jupiter.api.Test
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID

class TotpAuthenticatorSecretsTest {
    private val id = UUID.randomUUID()
    private val now = Instant.ofEpochSecond(1_234_567_890)
    // A fixed test vector avoids a random collision in adjacent time windows.
    private val random = object : SecureRandom() {
        override fun nextBytes(bytes: ByteArray) {
            for (index in bytes.indices) bytes[index] = (index + 1).toByte()
        }
    }

    @Test
    fun `RFC 6238 appendix B SHA1 vectors truncated to six digits including leading zeroes`() {
        val secret = "12345678901234567890".toByteArray()
        for ((time, expected) in mapOf(
            59L to "287082", 1_111_111_109L to "081804", 1_111_111_111L to "050471",
            1_234_567_890L to "005924", 2_000_000_000L to "279037", 20_000_000_000L to "353130",
        )) {
            assertThat(totp(secret, time / 30)).isEqualTo(expected)
        }
    }

    @Test
    fun `authenticators survive replica changes and reject replay, wrong accounts and tampering`() {
        val first = TotpAuthenticatorSecrets(random, KEY, "", false)
        val issued = first.issue(id)
        val second = TotpAuthenticatorSecrets(random, KEY, "", false)
        val step = now.epochSecond / 30
        val code = totp(Base32.decode(issued.secret), step)
        assertThat(issued.secret).matches("[A-Z2-7]{32}")
        assertThat(issued.encryptedSeed).hasSize(48)
        assertThat(second.verifyStep(id, issued.encryptedSeed, code, now, step - 1)).isEqualTo(step)
        assertThat(second.verifyStep(id, issued.encryptedSeed, code, now.plusSeconds(30), step - 1)).isEqualTo(step)
        assertThat(second.verifyStep(id, issued.encryptedSeed, code, now.minusSeconds(30), step - 1)).isEqualTo(step)
        assertThatThrownBy { second.verifyStep(id, issued.encryptedSeed, code, now, step) }
            .isInstanceOf(SecondFactorRequiredException::class.java)
        assertThatThrownBy { second.verifyStep(id, issued.encryptedSeed, code, now.plusSeconds(60), -1) }
            .isInstanceOf(SecondFactorRequiredException::class.java)
        assertThatThrownBy { second.verifyStep(UUID.randomUUID(), issued.encryptedSeed, code, now, -1) }
            .isInstanceOf(IdentityUnavailableException::class.java)
        issued.encryptedSeed[0] = (issued.encryptedSeed[0] + 1).toByte()
        assertThatThrownBy { second.verifyStep(id, issued.encryptedSeed, code, now, -1) }
            .isInstanceOf(IdentityUnavailableException::class.java)
    }

    @Test
    fun `missing production key fails closed and cannot reuse a rate-limit key`() {
        val missing = TotpAuthenticatorSecrets(random, "", "", false)
        assertThatThrownBy { missing.issue(id) }.isInstanceOf(IdentityUnavailableException::class.java)
        assertThatThrownBy { missing.recoveryVerifier("a".repeat(32)) }.isInstanceOf(IdentityUnavailableException::class.java)
        for (invalid in listOf("short", "$KEY=", KEY.dropLast(1) + "Z")) {
            assertThatThrownBy { TotpAuthenticatorSecrets(random, invalid, "", false) }
                .isInstanceOf(IllegalArgumentException::class.java)
        }
        assertThatThrownBy { TotpAuthenticatorSecrets(random, KEY, KEY, false) }
            .isInstanceOf(IllegalArgumentException::class.java)
        val dev = TotpAuthenticatorSecrets(random, "", "", true).issue(id)
        val step = now.epochSecond / 30
        val code = totp(Base32.decode(dev.secret), step)
        assertThatThrownBy { missing.verifyStep(id, dev.encryptedSeed, code, now, -1) }
            .isInstanceOf(IdentityUnavailableException::class.java)
        assertThat(TotpAuthenticatorSecrets(random, "", "", true).verifyStep(id, dev.encryptedSeed, code, now, -1))
            .isEqualTo(step)
    }

    private companion object {
        const val KEY = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY"
    }
}
