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

internal val BrowserSettings.nonceName get() = "$cookieName-csrf"

internal fun HttpServletRequest.cookieValue(name: String): String? =
    cookies?.singleOrNull { it.name == name }?.value

internal fun hostCookie(name: String, value: String?): String =
    ResponseCookie.from(name, value.orEmpty())
        .secure(true).httpOnly(true).path("/").sameSite("Strict")
        .apply { if (value == null) maxAge(0) }
        .build().toString()

// The HttpOnly nonce bootstraps anonymous login. Binding the proof to the current
// session also rejects a stale tab's logout after a different user signs in.
internal fun BrowserSettings.proof(nonce: String, session: String?): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(csrfKey.mac("$origin/$nonce/${session.orEmpty()}"))

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
class BrowserSecurity(private val settings: BrowserSettings) : OncePerRequestFilter() {
    private val authority = URI(settings.origin).rawAuthority
    private val boundedLogin = BoundedRequestBodyFilter(8192) { _, _ -> }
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
        val login = request.requestURI == BrowserApi.PATH_LOGIN_BROWSER
        val method = when (request.requestURI) {
            BrowserApi.PATH_GET_BROWSER_SESSION -> "GET"
            BrowserApi.PATH_LOGIN_BROWSER, BrowserApi.PATH_LOGOUT_BROWSER -> "POST"
            else -> {
                response.status = 404
                return
            }
        }
        if (request.method != method) {
            response.setHeader(HttpHeaders.ALLOW, method)
            response.status = 405
            return
        }
        if (request.queryString != null || request.ambiguousCookies() ||
            (!login && (request.contentLengthLong > 0 || request.getHeader(HttpHeaders.TRANSFER_ENCODING) != null))
        ) {
            response.status = 400
            return
        }
        val origins = request.getHeaders(HttpHeaders.ORIGIN).toList()
        val sites = request.getHeaders("Sec-Fetch-Site").toList()
        if (request.getHeaders(HttpHeaders.HOST).toList().singleOrNull() != authority ||
            (sites.isNotEmpty() && sites.singleOrNull() != "same-origin") ||
            ((method == "POST" || origins.isNotEmpty()) && origins.singleOrNull() != settings.origin) ||
            credentialHeaders.any { request.getHeader(it) != null } ||
            (login && settings.admin) ||
            (method == "POST" && !request.validProof())
        ) {
            response.status = 403
            return
        }
        if (login) boundedLogin.doFilter(request, response, chain)
        else chain.doFilter(request, response)
    }

    private fun HttpServletRequest.ambiguousCookies(): Boolean =
        cookies.orEmpty().count { it.name == settings.cookieName } > 1 ||
            cookies.orEmpty().count { it.name == settings.nonceName } > 1

    private fun HttpServletRequest.validProof(): Boolean {
        val nonce = cookieValue(settings.nonceName) ?: return false
        val expected = settings.proof(nonce, cookieValue(settings.cookieName))
        val supplied = getHeaders("X-CSRF-Token").toList().singleOrNull() ?: return false
        return MessageDigest.isEqual(expected.toByteArray(), supplied.toByteArray())
    }
}
