package com.cookie.identity.application

import com.cookie.identity.domain.CanonicalEmail
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID

class EmailCodesTest {
    @Test
    fun `proof is scoped by purpose and receipt and preserves leading zeroes`() {
        val codes = EmailCodes(SecureRandom(), TEST_RATE_LIMIT_SCOPE_HASHER)
        val now = Instant.parse("2026-10-10T10:00:00Z")
        val id = UUID.randomUUID()
        val code = "001024"
        val verifier = codes.verifier(id, EmailPurpose.SIGNUP, code)
        val challenge = EmailChallenge(
            EmailReceipt(id, now.plusSeconds(900)), EmailPurpose.SIGNUP,
            CanonicalEmail.parse("user@example.ru"), null, null, null, verifier, now,
        )
        assertThat(codes.matches(challenge, code)).isTrue()
        assertThat(codes.matches(challenge, "001023")).isFalse()
        assertThat(codes.matches(challenge, "1024")).isFalse()
        assertThat(codes.verifier(id, EmailPurpose.CHANGE, code)).isNotEqualTo(verifier)
        assertThat(codes.verifier(id, EmailPurpose.RESET, code)).isNotEqualTo(verifier)
        assertThat(codes.verifier(UUID.randomUUID(), EmailPurpose.SIGNUP, code)).isNotEqualTo(verifier)
        assertThat(challenge.toString()).doesNotContain("user@example.ru", code, verifier)
        for (invalid in listOf("01024", "0001024", "00001024", "００１０２４", "00102 ")) {
            val malformed = EmailChallenge(
                challenge.receipt, challenge.purpose, challenge.email, null, null, null,
                codes.verifier(id, challenge.purpose, invalid), now,
            )
            assertThat(codes.matches(malformed, invalid)).isFalse()
        }
    }

    @Test
    fun `mailbox codes have exactly six digits even for the smallest random draw`() {
        val codes = EmailCodes(SecureRandom(), TEST_RATE_LIMIT_SCOPE_HASHER)
        repeat(50) { assertThat(codes.generate()).matches("[0-9]{6}") }

        val random = object : SecureRandom() {
            override fun nextInt(bound: Int): Int {
                assertThat(bound).isEqualTo(1_000_000)
                return 0
            }
        }
        assertThat(EmailCodes(random, TEST_RATE_LIMIT_SCOPE_HASHER).generate()).isEqualTo("000000")
    }
}
