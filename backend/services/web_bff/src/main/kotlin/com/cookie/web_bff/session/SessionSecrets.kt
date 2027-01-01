package com.cookie.web_bff.session

import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private val random = SecureRandom()
private val base64 = Base64.getUrlEncoder().withoutPadding()
private val cookieFormat = Regex("[A-Za-z0-9_-]{43}")

internal fun randomId(): String = base64.encodeToString(ByteArray(32).also(random::nextBytes))

internal fun SecretKey.mac(value: String): ByteArray =
    Mac.getInstance("HmacSHA256").run {
        init(this@mac)
        doFinal(value.toByteArray())
    }

/** Distinct keys even if a deployment mistakenly reuses key material across hosts. */
class SessionSecrets(master: ByteArray, realm: String, origin: String) {
    private val masterKey = SecretKeySpec(master.also { require(it.size == 32) }, "HmacSHA256")
    private val context = "web-bff/v1/$realm/$origin"
    private val cipherKey = SecretKeySpec(masterKey.mac("$context/storage"), "AES")
    val csrfKey: SecretKey = SecretKeySpec(masterKey.mac("$context/csrf"), "HmacSHA256")
    internal val demoKey: SecretKey = SecretKeySpec(masterKey.mac("$context/demo"), "HmacSHA256")

    // Simultaneous first prepares on one session must issue the same opaque marker.
    internal fun deletionMarker(sessionHash: String): String =
        base64.encodeToString(masterKey.mac("$context/deletion-marker/$sessionHash"))

    internal fun receiptScope(address: String?): String =
        base64.encodeToString(masterKey.mac("$context/receipt-limit/${address ?: "direct"}"))

    internal fun hash(cookie: String): String? {
        if (!cookieFormat.matches(cookie)) return null
        return base64.encodeToString(MessageDigest.getInstance("SHA-256").digest("$context/$cookie".toByteArray()))
    }

    // Binding ciphertext to row and purpose prevents swapping credentials across sessions or fields.
    private fun cipher(mode: Int, nonce: ByteArray, id: String, field: String) =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, cipherKey, GCMParameterSpec(128, nonce))
            updateAAD("$context/$id/$field".toByteArray())
        }

    internal fun seal(id: String, field: String, value: String): ByteArray {
        val nonce = ByteArray(12).also(random::nextBytes)
        return nonce + cipher(Cipher.ENCRYPT_MODE, nonce, id, field).doFinal(value.toByteArray())
    }

    internal fun open(id: String, field: String, value: ByteArray): String {
        if (value.size < 28) throw SessionUnavailable(60)
        return try {
            cipher(Cipher.DECRYPT_MODE, value.copyOf(12), id, field)
                .doFinal(value, 12, value.size - 12).decodeToString()
        } catch (_: GeneralSecurityException) {
            // A corrupted record or misconfigured replica must not look like a logged-out user.
            throw SessionUnavailable(60)
        }
    }
}
