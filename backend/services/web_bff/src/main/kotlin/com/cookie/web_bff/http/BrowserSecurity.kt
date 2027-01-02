package com.cookie.web_bff.http

import com.cookie.platform.web.BoundedRequestBodyFilter
import com.cookie.web_bff.generated.browser.api.BrowserApi
import com.cookie.web_bff.session.BrowserSettings
import com.cookie.web_bff.session.mac
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpHeaders
import org.springframework.http.ResponseCookie
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import java.net.URI
import java.security.MessageDigest
import java.util.Base64

internal const val DELETION_COOKIE = "__Host-web-deletion"
internal val BrowserSettings.nonceName get() = "$cookieName-csrf"

internal fun HttpServletRequest.cookieValue(name: String): String? =
    cookies?.singleOrNull { it.name == name }?.value

internal fun hostCookie(name: String, value: String): String =
    ResponseCookie.from(name, value)
        .secure(true).httpOnly(true).path("/").sameSite("Strict")
        .build().toString()

// The HttpOnly nonce bootstraps anonymous login. Binding the proof to the current
// session also rejects a stale tab's logout after a different user signs in.
internal fun BrowserSettings.proof(nonce: String, session: String?): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(csrfKey.mac("$origin/$nonce/${session.orEmpty()}"))

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
class BrowserSecurity(private val settings: BrowserSettings) : OncePerRequestFilter() {
    private val authority = URI(settings.origin).rawAuthority
    private val boundedJson = BoundedRequestBodyFilter(8192) { _, _ -> }
    private val credentialHeaders = listOf(
        HttpHeaders.AUTHORIZATION, "Proxy-Authorization", "X-User-Id", "X-Account-Id",
        "X-Forwarded-User", "X-Role", "X-Access-Token", "X-Refresh-Token",
    )

    override fun shouldNotFilter(request: HttpServletRequest): Boolean =
        request.requestURI == "/healthz" || request.requestURI == "/readyz"

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store")
        response.setHeader("Referrer-Policy", "no-referrer")
        response.setHeader("X-Content-Type-Options", "nosniff")
        val path = request.requestURI
        val login = path == BrowserApi.PATH_LOGIN_BROWSER
        val shared = path in sharedPaths
        if (!shared && (!settings.live || settings.admin != (path in activationPaths))) {
            response.status = 404
            return
        }
        val method = when (path) {
            BrowserApi.PATH_GET_BROWSER_LOCALE -> if (request.method == "PATCH") "PATCH" else "GET"
            in reads -> "GET"
            in writes -> "POST"
            else -> {
                response.status = 404
                return
            }
        }
        val mutation = method != "GET"
        val body = mutation && path !in emptyWrites
        if (request.method != method) {
            response.setHeader(HttpHeaders.ALLOW, method)
            response.status = 405
            return
        }
        if (request.queryString != null || request.ambiguousCookies() ||
            (!body && (request.contentLengthLong > 0 || request.getHeader(HttpHeaders.TRANSFER_ENCODING) != null))
        ) {
            response.status = 400
            return
        }
        val origins = request.getHeaders(HttpHeaders.ORIGIN).toList()
        val sites = request.getHeaders("Sec-Fetch-Site").toList()
        if (request.getHeaders(HttpHeaders.HOST).toList().singleOrNull() != authority ||
            (sites.isNotEmpty() && sites.singleOrNull() != "same-origin") ||
            ((mutation || origins.isNotEmpty()) && origins.singleOrNull() != settings.origin) ||
            credentialHeaders.any { request.getHeader(it) != null } ||
            (login && settings.admin && !settings.live) ||
            (mutation && !request.validProof())
        ) {
            response.status = 403
            return
        }
        if (body) boundedJson.doFilter(request, response, chain)
        else chain.doFilter(request, response)
    }

    private fun HttpServletRequest.ambiguousCookies(): Boolean =
        cookies.orEmpty().count { it.name == settings.cookieName } > 1 ||
            cookies.orEmpty().count { it.name == settings.nonceName } > 1 ||
            cookies.orEmpty().count { it.name == DELETION_COOKIE } > 1

    private fun HttpServletRequest.validProof(): Boolean {
        val nonce = cookieValue(settings.nonceName) ?: return false
        val expected = settings.proof(nonce, cookieValue(settings.cookieName))
        val supplied = getHeaders("X-CSRF-Token").toList().singleOrNull() ?: return false
        return MessageDigest.isEqual(expected.toByteArray(), supplied.toByteArray())
    }

    private companion object {
        val sharedPaths = setOf(BrowserApi.PATH_GET_BROWSER_SESSION, BrowserApi.PATH_LOGIN_BROWSER, BrowserApi.PATH_LOGOUT_BROWSER)
        val activationPaths = setOf(BrowserApi.PATH_START_BROWSER_ACTIVATION, BrowserApi.PATH_CONFIRM_BROWSER_ACTIVATION)
        val emptyWrites = setOf(
            BrowserApi.PATH_LOGOUT_BROWSER, BrowserApi.PATH_PREPARE_BROWSER_DELETION, BrowserApi.PATH_GET_BROWSER_DELETION_STATUS,
        )
        val reads = setOf(
            BrowserApi.PATH_GET_BROWSER_SESSION, BrowserApi.PATH_GET_BROWSER_CONFIG, BrowserApi.PATH_GET_BROWSER_ACCOUNT,
            BrowserApi.PATH_LIST_BROWSER_SESSIONS, BrowserApi.PATH_GET_BROWSER_EMAIL_CHANGES,
        )
        val writes = activationPaths + emptyWrites + setOf(
            BrowserApi.PATH_LOGIN_BROWSER, BrowserApi.PATH_START_BROWSER_SIGNUP, BrowserApi.PATH_COMPLETE_BROWSER_SIGNUP,
            BrowserApi.PATH_START_BROWSER_PASSWORD_RESET, BrowserApi.PATH_COMPLETE_BROWSER_PASSWORD_RESET,
            BrowserApi.PATH_START_BROWSER_EMAIL_CHANGE, BrowserApi.PATH_COMPLETE_BROWSER_EMAIL_CHANGE,
            BrowserApi.PATH_CHANGE_BROWSER_PASSWORD, BrowserApi.PATH_REVOKE_BROWSER_SESSIONS,
            BrowserApi.PATH_SETUP_BROWSER_TWO_FACTOR, BrowserApi.PATH_CONFIRM_BROWSER_TWO_FACTOR,
            BrowserApi.PATH_DISABLE_BROWSER_TWO_FACTOR, BrowserApi.PATH_ROTATE_BROWSER_RECOVERY_CODES,
            BrowserApi.PATH_REQUEST_BROWSER_DELETION,
        )
    }
}
