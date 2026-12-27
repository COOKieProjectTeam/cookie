package com.cookie.notification.security

import com.cookie.notification.delivery.NotificationTemplates
import com.nimbusds.jose.EncryptionMethod
import com.nimbusds.jose.JWEAlgorithm
import com.nimbusds.jose.JWEHeader
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.RSAEncrypter
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.net.URI
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

class VerificationPayloadDecryptorTest {
    @TempDir lateinit var directory: Path
    private val now = Instant.parse("2026-09-17T12:00:00Z")
    private val mapper = JsonMapper.builder().build()
    private val attempt = UUID.fromString("0198c4a5-68b5-7def-8123-456789abcdef")
    private val token = "v1e.$attempt.0198c4a5-68b5-7def-9234-56789abcdef0.${"A".repeat(43)}"

    @Test fun `decrypts Identity delivery with both active and retiring keys without exposing secrets`() {
        val active = key("current")
        val retiring = key("retiring")
        val decryptor = decryptor(active, retiring)
        listOf(active, retiring).forEach {
            val result = decryptor.decrypt(encrypt(it), attempt, now.plusSeconds(300))
            assertThat(result.recipient).isEqualTo("person@example.test")
            assertThat(result.token).isEqualTo(token)
            assertThat(result.locale).isEqualTo("en")
            assertThat(result.toString()).doesNotContain(token, "person@example.test")
        }
    }

    @ParameterizedTest(name = "locale JSON: {0}")
    @ValueSource(strings = ["<omitted>", "null", "\"de-DE\"", "\"\"", "42", "\"ru-RU\""])
    fun `Identity email with absent null or unsupported locale uses Russian fallback`(localeJson: String) {
        val key = key("current")
        val compact = encrypt(key, localeJson = localeJson.takeUnless { it == "<omitted>" })
        val email = decryptor(key).decrypt(compact, attempt, now.plusSeconds(300))
        assertThat(email.recipient).isEqualTo("person@example.test")
        assertThat(email.token).isEqualTo(token)
        assertThat(email.locale).isEqualTo("ru")
        val template = NotificationTemplates(URI.create("https://cookie.invalid/verify-email")).verification(email)
        assertThat(template.subject).isEqualTo("Подтвердите email в COOKie")
    }

    @Test fun `mail actions require six ASCII digits and allow links only for signup and reset`() {
        val key = key("current")
        val decryptor = decryptor(key)
        val templates = NotificationTemplates(URI.create("https://cookie.invalid/verify-email"))
        for (purpose in listOf("signup", "reset", "change")) {
            val compact = encrypt(key, action = purpose, code = "000042")
            val email = decryptor.decrypt(compact, attempt, now.plusSeconds(300))
            val content = templates.verification(email)
            assertThat(email.code).isEqualTo("000042")
            assertThat(content.text).contains("000042", "15 minutes")
            if (purpose == "change") {
                assertThat(content.text + content.html).doesNotContain("https:", "href", attempt.toString())
            } else {
                assertThat(content.text).contains("#action=$purpose&challengeId=$attempt&code=000042")
                assertThat(content.html).contains("&amp;challengeId=$attempt&amp;code=000042")
            }
            assertThat(content.subject).doesNotContain("000042", "person@example.test")
            assertThat(email.toString() + content.toString()).doesNotContain("000042", "person@example.test")
        }
        for (notice in listOf("login", "password_changed", "email_changed", "factor_changed")) {
            val email = decryptor.decrypt(encrypt(key, action = notice), attempt, now.plusSeconds(300))
            val content = templates.verification(email)
            assertThat(content.text + content.html).doesNotContain("https:", "href", "person@example.test")
            assertThat(content.text).contains("contact support")
        }
        for ((action, code) in listOf("login" to "000042", "change" to null, "reset" to "bad",
            "signup" to "0123456", "reset" to "12345", "change" to "00000042",
            "signup" to "１２３４５６", "unknown" to null, null to "000042")) {
            assertThatThrownBy {
                decryptor.decrypt(encrypt(key, action = action, code = code), attempt, now.plusSeconds(300))
            }.isInstanceOf(InvalidVerificationPayloadException::class.java)
        }
    }

    @Test fun `rejects expiry aggregate or encryption profile substitution`() {
        val key = key("current")
        val decryptor = decryptor(key)
        assertThatThrownBy { decryptor.decrypt(encrypt(key), attempt, now.plusSeconds(600)) }
            .isInstanceOf(InvalidVerificationPayloadException::class.java)
        assertThatThrownBy { decryptor.decrypt(encrypt(key), UUID.randomUUID(), now.plusSeconds(300)) }
            .isInstanceOf(InvalidVerificationPayloadException::class.java)
        assertThatThrownBy { decryptor.decrypt(encrypt(key, EncryptionMethod.A128GCM), attempt, now.plusSeconds(300)) }
            .isInstanceOf(InvalidVerificationPayloadException::class.java)
    }

    @Test fun `missing decryption kid is unavailable rather than plaintext fallback`() {
        val active = key("one")
        val unknown = key("two")
        assertThatThrownBy { decryptor(active).decrypt(encrypt(unknown), attempt, now.plusSeconds(300)) }
            .isInstanceOf(DecryptionKeyUnavailableException::class.java)
    }

    @Test fun `lost mounted key fails readiness and decryption after bounded cache expires`() {
        val active = key("current")
        val path = Files.writeString(directory.resolve("current.jwk"), active.toJSONString())
        var current = now
        val clock = object : Clock() {
            override fun instant(): Instant = current
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
        }
        val decryptor = VerificationPayloadDecryptor(listOf(path), mapper, clock, true)
        assertThat(decryptor.ready()).isTrue()
        Files.delete(path)
        current = now.plusSeconds(6)
        assertThat(decryptor.ready()).isFalse()
        assertThatThrownBy { decryptor.decrypt(encrypt(active), attempt, now.plusSeconds(300)) }
            .isInstanceOf(DecryptionKeyUnavailableException::class.java)
        Files.writeString(path, active.toJSONString())
        assertThat(decryptor.ready()).isTrue()
    }

    @Test fun `lost retiring key does not block jobs encrypted for a healthy active key`() {
        val active = key("current"); val retiring = key("retiring")
        val activePath = Files.writeString(directory.resolve("current.jwk"), active.toJSONString())
        val retiringPath = Files.writeString(directory.resolve("retiring.jwk"), retiring.toJSONString())
        var current = now
        val clock = object : Clock() {
            override fun instant() = current
            override fun getZone() = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
        }
        val decryptor = VerificationPayloadDecryptor(listOf(activePath, retiringPath), mapper, clock, true)
        Files.delete(retiringPath)
        current = now.plusSeconds(6)
        assertThat(decryptor.ready()).isFalse()
        assertThatThrownBy { decryptor.decrypt(encrypt(retiring), attempt, now.plusSeconds(300)) }
            .isInstanceOf(DecryptionKeyUnavailableException::class.java)
        assertThat(decryptor.decrypt(encrypt(active), attempt, now.plusSeconds(300)).token).isEqualTo(token)
        Files.writeString(retiringPath, retiring.toJSONString())
        assertThat(decryptor.ready()).isTrue()
        assertThat(decryptor.decrypt(encrypt(retiring), attempt, now.plusSeconds(300)).token).isEqualTo(token)
    }

    private fun key(kid: String) = RSAKeyGenerator(2048).keyID(kid).keyUse(KeyUse.ENCRYPTION)
        .algorithm(JWEAlgorithm.RSA_OAEP_256).generate()
    private fun decryptor(vararg keys: RSAKey): VerificationPayloadDecryptor = VerificationPayloadDecryptor(
        keys.map { Files.writeString(directory.resolve("${it.keyID}.jwk"), it.toJSONString()) }, mapper,
        Clock.fixed(now, ZoneOffset.UTC), true)
    private fun encrypt(key: RSAKey, encryption: EncryptionMethod = EncryptionMethod.A256GCM,
                        localeJson: String? = "\"en-GB\"", action: String? = null, code: String? = null): String {
        val body = mapper.createObjectNode().put("registrationAttemptId", attempt.toString())
            .put("recipientEmail", "person@example.test")
            .put("expiresAt", now.plusSeconds(300).toString())
        if (action == null) body.put("token", token) else body.put("action", action)
        if (code != null) body.put("code", code)
        if (localeJson != null) body.set("locale", mapper.readTree(localeJson))
        return JWEObject(JWEHeader.Builder(JWEAlgorithm.RSA_OAEP_256, encryption).contentType("application/json")
            .keyID(key.keyID).build(), Payload(mapper.writeValueAsString(body))).apply { encrypt(RSAEncrypter(key)) }.serialize()
    }
}
