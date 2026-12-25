package com.cookie.web_bff.http

import com.cookie.web_bff.generated.browser.api.BrowserApi
import com.cookie.web_bff.generated.browser.model.BrowserLogin
import com.cookie.web_bff.generated.browser.model.BrowserSession
import com.cookie.web_bff.session.BrowserSettings
import com.cookie.web_bff.session.LoginDenied
import com.cookie.web_bff.session.LoginConflict
import com.cookie.web_bff.session.SessionService
import com.cookie.web_bff.session.SessionUnavailable
import com.cookie.web_bff.session.randomId
import jakarta.servlet.http.HttpServletRequest
import org.springframework.dao.DataAccessException
import org.springframework.http.HttpHeaders
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.transaction.TransactionException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestController

@RestController
class BrowserController(
    private val request: HttpServletRequest,
    private val settings: BrowserSettings,
    private val sessions: SessionService,
) : BrowserApi {
    override fun getBrowserSession(): ResponseEntity<BrowserSession> {
        val session = request.cookieValue(settings.cookieName)
        val authenticated = session != null && !settings.admin && sessions.current(session)
        val existing = request.cookieValue(settings.nonceName)?.takeIf { it.matches(NONCE) }
        val nonce = if (authenticated || settings.admin) existing ?: randomId() else sessions.anonymousNonce(existing)
        val response = ResponseEntity.ok()
        if (existing != nonce) response.header(HttpHeaders.SET_COOKIE, hostCookie(settings.nonceName, nonce))
        return response.body(BrowserSession(authenticated, settings.proof(nonce, session)))
    }

    override fun loginBrowser(xCSRFToken: String, browserLogin: BrowserLogin): ResponseEntity<BrowserSession> {
        if (browserLogin.email.codePointsCount() !in 1..254 || browserLogin.password.codePointsCount() !in 1..1024) {
            return ResponseEntity.badRequest().build()
        }
        if (request.cookieValue(settings.cookieName)?.let(sessions::current) == true) {
            return ResponseEntity.status(409).build()
        }
        val intent = request.cookieValue(settings.nonceName) ?: return ResponseEntity.status(403).build()
        val session = sessions.login(browserLogin.email, browserLogin.password, intent)
        val nonce = randomId()
        return ResponseEntity.ok()
            .header(HttpHeaders.SET_COOKIE, hostCookie(settings.cookieName, session), hostCookie(settings.nonceName, nonce))
            .body(BrowserSession(true, settings.proof(nonce, session)))
    }

    override fun logoutBrowser(xCSRFToken: String): ResponseEntity<Unit> {
        sessions.logout(request.cookieValue(settings.cookieName), request.cookieValue(settings.nonceName))
        // A delayed Set-Cookie with Max-Age=0 would erase a subsequent login on the same origin.
        return ResponseEntity.noContent().build()
    }

    private fun String.codePointsCount() = codePointCount(0, length)

    @ExceptionHandler(LoginConflict::class)
    fun conflict(): ResponseEntity<Unit> = ResponseEntity.status(409).build()

    @ExceptionHandler(LoginDenied::class)
    fun denied(): ResponseEntity<Unit> = ResponseEntity.status(401).build()

    @ExceptionHandler(HttpMessageNotReadableException::class)
    fun invalid(): ResponseEntity<Unit> = ResponseEntity.badRequest().build()

    @ExceptionHandler(SessionUnavailable::class, DataAccessException::class, TransactionException::class)
    fun unavailable(failure: Exception): ResponseEntity<Unit> {
        val delay = (failure as? SessionUnavailable)?.retryAfterSeconds ?: 2L
        return ResponseEntity.status(503).header(HttpHeaders.RETRY_AFTER, delay.coerceAtLeast(1).toString()).build()
    }

    private companion object {
        val NONCE = Regex("[A-Za-z0-9_-]{43}")
    }
}
