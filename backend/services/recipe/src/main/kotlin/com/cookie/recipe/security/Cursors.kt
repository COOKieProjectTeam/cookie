package com.cookie.recipe.security

import com.cookie.recipe.RecipeFailure
import com.cookie.recipe.config.RecipeProperties
import org.springframework.stereotype.Component
import java.security.MessageDigest
import java.time.Clock
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = ["cookie.recipe.mode"], havingValue = "api", matchIfMissing = true)
class Cursors(properties: RecipeProperties, private val clock: Clock) {
    private val secret = SecretKeySpec(properties.cursorKey.toByteArray().also { require(it.size >= 32) }, "HmacSHA256")
    private fun sign(text: String) = Mac.getInstance("HmacSHA256").apply { init(secret) }.doFinal(text.toByteArray())
    private fun encode(data: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(data)
    fun issue(scope: String, revision: String, last: String): String {
        val data = encode("1|$revision|${clock.instant().epochSecond + 900}|$last".toByteArray())
        return "$data.${encode(sign("$scope:$data"))}"
    }
    fun after(token: String?, scope: String, revision: String): String? {
        if (token == null) return null
        try {
            require(token.length <= 2048)
            val data = token.substringBefore('.')
            val signature = token.substringAfter('.')
            require(MessageDigest.isEqual(encode(sign("$scope:$data")).toByteArray(), signature.toByteArray()))
            val parts = String(Base64.getUrlDecoder().decode(data)).split('|', limit = 4)
            require(parts.size == 4 && parts[0] == "1")
            if (revision != parts[1] || clock.instant().epochSecond >= parts[2].toLong()) throw RecipeFailure("CURSOR_STALE", 409)
            return parts[3]
        } catch (_: IllegalArgumentException) {
            throw RecipeFailure("INVALID_CURSOR")
        }
    }
}
