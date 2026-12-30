package com.cookie.web_bff.session

import com.cookie.platform.web.BoundedHttpExchange
import com.cookie.platform.web.security.BoundedJwksSource
import com.cookie.platform.web.security.IdentityAccessTokenVerifier
import com.cookie.web_bff.generated.browser.model.BrowserCurrentAccount
import org.springframework.core.env.Environment
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.time.Clock
import java.time.Duration
import java.util.UUID

/** Static deployment destinations only. No path, headers or authentication supplied by a caller. */
internal fun serviceOrigin(env: Environment, name: String): URI {
    val uri = URI(env.getRequiredProperty("web-bff.$name-origin"))
    val local = env.activeProfiles.isNotEmpty() && env.activeProfiles.all { it in setOf("dev", "test") }
    require(uri.scheme == "https" || (local && uri.scheme == "http" &&
        uri.host in setOf(name, "localhost", "127.0.0.1")))
    require(uri.host != null && uri.userInfo == null && uri.rawPath.isEmpty() &&
        uri.rawQuery == null && uri.rawFragment == null && uri.port != 0 && uri.port <= 65535)
    return uri
}

// Only the configured ingress may replace the peer IP. No forwarded chain is copied.
internal fun clientAddress(proxy: String): String? {
    val request = (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request ?: return null
    val peer = request.remoteAddr
    if (proxy.isEmpty()) return peer
    val forwarded = request.getHeaders("X-Forwarded-For").toList().singleOrNull() ?: return peer
    if (!forwarded.matches(Regex("[0-9a-fA-F:.]{3,45}"))) return peer
    val trusted = runCatching { InetAddress.getAllByName(proxy).any { it.hostAddress == peer } }.getOrDefault(false)
    if (!trusted) return peer
    return runCatching { InetAddress.getByName(forwarded).hostAddress }.getOrDefault(peer)
}

internal fun HttpHeaders.retryDelay(): Long? =
    firstValue("Retry-After").orElse("").toLongOrNull()?.coerceIn(1, Int.MAX_VALUE.toLong())

// These statuses are conclusive at headers, even if the body stalls, exceeds
// the byte limit or is truncated. Other errors still need bounded body checks.
internal fun BoundedHttpExchange.sendUpstream(request: HttpRequest, timeout: Duration, maximumBytes: Int) = try {
    send(request, timeout, maximumBytes) { info ->
        when (val status = info.statusCode()) {
            429 -> ApiFailure(status, "RATE_LIMITED", info.headers().retryDelay() ?: 1)
            in 500..599 -> SessionUnavailable(info.headers().retryDelay() ?: 2)
            else -> null
        }
    }
} catch (failure: ApiFailure) {
    throw failure
} catch (failure: SessionUnavailable) {
    throw failure
} catch (_: Exception) {
    throw SessionUnavailable()
}

internal class SiteIdentity(env: Environment, val mapper: ObjectMapper) : LiveSessions {
    private val source = serviceOrigin(env, "identity")
    private val user = serviceOrigin(env, "user")
    private val timeout = Duration.ofSeconds(5)
    private val http = BoundedHttpExchange(
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build(),
    )
    private val keys = BoundedJwksSource(source.resolve("/v1/auth/jwks"), http)
    private val verifier = IdentityAccessTokenVerifier(
        keys::fetch, env.getRequiredProperty("web-bff.issuer").also { require(it.isNotBlank()) },
        env.getRequiredProperty("web-bff.audience").also { require(it.isNotBlank()) }, Clock.systemUTC(),
    )
    private val proxy = env.getProperty("web-bff.trusted-proxy", "").trim()

    fun address(): String? = clientAddress(proxy)?.let { InetAddress.ofLiteral(it).hostAddress }

    fun call(
        action: String,
        body: Any? = null,
        session: AuthorizedSession? = null,
        expected: Int = 200,
        key: UUID? = null,
        clientIp: String? = address(),
    ): JsonNode {
        val profile = action == "profile"
        val target = if (profile) user.resolve("/v1/me/profile") else source.resolve("/v1/auth/$action")
        val request = HttpRequest.newBuilder(target).timeout(timeout).header("Accept", "application/json")
        if (session != null) request.header("Authorization", "Bearer " + session.token)
        if (key != null) request.header("Idempotency-Key", key.toString())
        clientIp?.let { request.header("X-Forwarded-For", it) }
        if (body != null) {
            request.header("Content-Type", "application/json")
            request.method(if (profile) "PATCH" else "POST", HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body)))
        }
        val response = http.sendUpstream(request.build(), timeout, if (action == "sessions") 524_288 else 65_536)
        val status = response.statusCode()
        if (status != expected) {
            // Only Identity's empty, uncached 404 can count as a missing capability.
            if (action == "account-deletion-status" && status == 404 &&
                (response.body().isNotEmpty() || response.headers().allValues("Cache-Control").none {
                    value -> value.split(',').any { it.trim().equals("no-store", true) }
                })
            ) throw SessionUnavailable()
            if (status !in setOf(400, 401, 403, 404, 409, 413)) throw SessionUnavailable()
            val code = runCatching { mapper.readTree(response.body()).path("code").asString() }.getOrNull()
                ?.takeIf { it.matches(Regex("[A-Z][A-Z_0-9]{1,63}")) }
                ?: if (status == 404) "NOT_FOUND" else "REQUEST_REJECTED"
            throw ApiFailure(status, code)
        }
        if (expected == 204) return mapper.createObjectNode()
        return try {
            mapper.readTree(response.body()).also { require(it.isObject) }
        } catch (_: Exception) { throw SessionUnavailable() }
    }

    inline fun <reified T : Any> read(value: JsonNode): T =
        try { mapper.treeToValue(value, T::class.java) } catch (_: Exception) { throw SessionUnavailable() }

    private fun refreshToken(data: JsonNode): String {
        val field = data.required("refreshToken")
        require(field.isString)
        return field.asString().also { require(it.codePointCount(0, it.length) in 32..512) }
    }

    private fun lifetime(data: JsonNode, name: String): Long {
        val value = data.required(name)
        require(value.isIntegralNumber && value.canConvertToLong())
        return value.asLong()
    }

    private fun credentials(data: JsonNode, login: Boolean): Credentials = try {
        val access = data.required("accessToken").asString()
        val principal = verifier.authenticate(access)
        if (login) require(principal.accountId.toString() == data.required("user").required("id").asString())
        // The signed expiry is second-granular. Refresh early enough for one bounded call.
        val remaining = Duration.between(java.time.Instant.now(), principal.tokenExpiresAt).seconds - timeout.seconds
        Credentials(access, refreshToken(data),
            minOf(remaining, lifetime(data, "accessTokenExpiresIn")),
            lifetime(data, "refreshTokenExpiresIn"), principal.accountId, requireNotNull(principal.sessionId))
    } catch (_: Exception) {
        // A refresh is retried using its existing key. A failed new login has no durable session yet.
        if (login) runCatching { logout(refreshToken(data)) }
        throw SessionUnavailable()
    }

    override fun signIn(name: String, password: String, factor: String?): Credentials {
        if (!verifier.ready()) verifier.refresh()
        if (!verifier.ready()) throw SessionUnavailable()
        val form = mutableMapOf("email" to name, "password" to password)
        if (factor != null) form["secondFactor"] = factor
        return credentials(call("email/login", form), true)
    }

    override fun active(session: AuthorizedSession): Boolean = try {
        val account = read<BrowserCurrentAccount>(call("account", session = session))
        account.id == session.account
    } catch (e: ApiFailure) {
        if (e.code == "INVALID_ACCESS_TOKEN") false else throw SessionUnavailable(e.delay ?: 2)
    }

    override fun refresh(token: String, key: UUID): Credentials = try {
        credentials(call("refresh", mapOf("refreshToken" to token), key = key), false)
    } catch (e: ApiFailure) {
        if (e.status == 401 && e.code == "INVALID_REFRESH_TOKEN") throw LoginDenied()
        throw SessionUnavailable(e.delay ?: 2)
    }

    override fun logout(token: String) {
        try {
            call("logout", mapOf("refreshToken" to token), expected = 204)
        } catch (e: ApiFailure) {
            if (e.code != "INVALID_REFRESH_TOKEN") throw SessionUnavailable(e.delay ?: 2)
        }
    }
}
