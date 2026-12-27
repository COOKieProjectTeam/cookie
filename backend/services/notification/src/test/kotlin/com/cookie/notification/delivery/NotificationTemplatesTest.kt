package com.cookie.notification.delivery

import com.cookie.notification.domain.ReminderKind
import com.cookie.notification.security.EmailAction
import com.cookie.notification.security.VerificationEmail
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.net.URI
import java.time.Instant
import java.util.UUID

class NotificationTemplatesTest {
    @Test fun `planner intents only cover menu readiness and generation failure`() {
        val templates = NotificationTemplates(URI.create("https://links.example.test/verify"))
        val kinds = ReminderKind.entries.filter { it.planning }.map { it.name }
        assertThat(kinds).containsExactlyInAnyOrder("FIRST_PLAN_READY", "NEXT_PLAN_READY", "PLAN_GENERATION_FAILED")
        kinds.forEach { kind ->
            val english = templates.push(kind, "en").body
            assertThat(english).isNotBlank()
            assertThat(templates.push(kind, "ru").body).isNotBlank().isNotEqualTo(english)
        }
    }

    @Test fun `verification uses configured HTTPS fragment and locale without leaking through toString`() {
        val templates = NotificationTemplates(URI.create("https://links.example.test/verify"))
        val email = VerificationEmail("person@example.test", "secret-token", "en-GB", Instant.now())
        val content = templates.verification(email)
        assertThat(content.text).contains("https://links.example.test/verify#token=secret-token")
        assertThat(content.text).doesNotContain("registrationProof", "person@example.test")
        assertThat(content.subject).isEqualTo("Confirm your COOKie email")
        assertThat(content.toString()).doesNotContain("secret-token")
        assertThat(templates.verification(VerificationEmail(email.recipient, email.token, "ru", email.expiresAt)).subject)
            .contains("Подтвердите")
    }
    @Test fun `new email requires manual OTP in both languages and both message parts`() {
        val templates = NotificationTemplates(URI.create("https://links.example.test/verify"))
        val id = UUID.randomUUID()
        for (locale in listOf("ru", "en")) {
            val email = VerificationEmail("new@example.test", "", locale, Instant.now(), EmailAction.CHANGE, id, "000042")
            val content = templates.verification(email)
            for (part in listOf(content.text, content.html)) {
                assertThat(part).contains("000042", "15").doesNotContain("https:", "href", id.toString(), "#action=")
            }
            assertThat(content.subject).doesNotContain("000042")
        }
    }

    @Test fun `link configuration rejects credentials fragments and plain HTTP`() {
        listOf("http://links.example.test", "https://u:p@links.example.test", "https://links.example.test/#x", "https://links.example.test/?token=x")
            .forEach { value -> assertThatThrownBy { NotificationTemplates(URI.create(value)) }.isInstanceOf(IllegalArgumentException::class.java) }
    }
}
