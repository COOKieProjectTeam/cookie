package com.cookie.web_bff.http

import com.cookie.web_bff.generated.browser.api.BrowserApi
import com.cookie.web_bff.generated.browser.model.*
import com.cookie.web_bff.session.*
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
        val authenticated = session != null && (!settings.admin || settings.live) && sessions.current(session)
        val existing = request.cookieValue(settings.nonceName)?.takeIf { it.matches(NONCE) }
        val nonce = if (authenticated || (settings.admin && !settings.live)) existing ?: randomId() else sessions.anonymousNonce(existing)
        val response = ResponseEntity.ok()
        if (existing != nonce) response.header(HttpHeaders.SET_COOKIE, hostCookie(settings.nonceName, nonce))
        return response.body(BrowserSession(authenticated, settings.proof(nonce, session)))
    }

    override fun loginBrowser(xCSRFToken: String, browserLogin: BrowserLogin): ResponseEntity<BrowserSession> {
        val name = if (settings.admin) {
            if (browserLogin.email != null || browserLogin.secondFactor?.matches(Regex("[0-9]{6}")) != true) throw invalid()
            browserLogin.login?.takeIf { it.matches(Regex("[a-z][a-z0-9._-]{2,63}")) }
        } else {
            if (browserLogin.login != null) throw invalid()
            browserLogin.email?.takeIf { it.isNotBlank() && (settings.live || it.codePointsCount() <= 254) }
        } ?: throw invalid()
        if (browserLogin.password.codePointsCount() !in 1..1024) throw invalid()
        if (cookie()?.let(sessions::current) == true) throw LoginConflict()
        val intent = nonce()
        val session = if (browserLogin.secondFactor == null) sessions.login(name, browserLogin.password, intent)
            else sessions.login(name, browserLogin.password, intent, browserLogin.secondFactor)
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

    private val operations get() = sessions.account ?: throw ApiFailure(403, "ACCESS_DENIED")
    private val site get() = operations.site
    private fun cookie() = request.cookieValue(settings.cookieName)
    private fun nonce() = request.cookieValue(settings.nonceName) ?: throw ApiFailure(403, "INVALID_CSRF")
    private fun noContent(): ResponseEntity<Unit> = ResponseEntity.noContent().build()

    private fun <T> account(checkLive: Boolean = false, action: (AuthorizedSession) -> T): T {
        val auth = sessions.authorized(cookie(), checkLive) ?: throw ApiFailure(401, "INVALID_ACCESS_TOKEN")
        return try {
            action(auth)
        } catch (failure: ApiFailure) {
            if (failure.code == "INVALID_ACCESS_TOKEN") sessions.store.invalidate(auth)
            throw failure
        }
    }

    override fun getBrowserConfig() = ResponseEntity.ok(site.read<BrowserIdentityConfig>(site.call("config")))

    override fun startBrowserSignup(xCSRFToken: String, browserEmailChallengeStart: BrowserEmailChallengeStart) =
        startEmail("email/signup/start", browserEmailChallengeStart)

    override fun startBrowserPasswordReset(xCSRFToken: String, browserEmailChallengeStart: BrowserEmailChallengeStart) =
        startEmail("password/reset/start", browserEmailChallengeStart)

    private fun startEmail(path: String, input: BrowserEmailChallengeStart) = ResponseEntity.accepted()
        .body(site.read<BrowserEmailChallengeReceipt>(site.call(path, input, expected = 202)))

    override fun completeBrowserSignup(xCSRFToken: String, browserEmailSignupCompletion: BrowserEmailSignupCompletion): ResponseEntity<Unit> {
        site.call("email/signup/complete", browserEmailSignupCompletion, expected = 204)
        return noContent()
    }

    override fun completeBrowserPasswordReset(
        xCSRFToken: String, browserPasswordResetCompletion: BrowserPasswordResetCompletion,
    ): ResponseEntity<Unit> {
        site.call("password/reset/complete", browserPasswordResetCompletion, expected = 204)
        // The confirmation may belong to a different account. Identity checks the live sid on next use.
        return noContent()
    }

    override fun getBrowserAccount() = account { ResponseEntity.ok(operations.account(it)) }

    override fun listBrowserSessions() = account {
        ResponseEntity.ok(site.read<BrowserAccountSessions>(site.call("sessions", session = it)))
    }

    override fun revokeBrowserSessions(xCSRFToken: String, browserSessionRevocation: BrowserSessionRevocation) = account {
        operations.revoke(it, browserSessionRevocation)
        noContent()
    }

    override fun getBrowserLocale() = account(true) { ResponseEntity.ok(operations.locale(it)) }

    override fun updateBrowserLocale(xCSRFToken: String, browserLocale: BrowserLocale) = account(true) {
        ResponseEntity.ok(operations.locale(it, browserLocale))
    }

    override fun startBrowserEmailChange(xCSRFToken: String, browserEmailChangeStart: BrowserEmailChangeStart) = account {
        ResponseEntity.accepted().body(operations.startChange(it, browserEmailChangeStart))
    }

    override fun getBrowserEmailChanges() = account(true) { ResponseEntity.ok(operations.pending(it)) }

    override fun completeBrowserEmailChange(
        xCSRFToken: String, browserEmailChangeCompletion: BrowserEmailChangeCompletion,
    ) = account {
        site.call("email/change/complete", browserEmailChangeCompletion, it, 204)
        operations.closeAll(it)
        noContent()
    }

    override fun changeBrowserPassword(xCSRFToken: String, browserPasswordChange: BrowserPasswordChange) = account {
        site.call("password/change", browserPasswordChange, it, 204)
        operations.closeAll(it)
        noContent()
    }

    override fun setupBrowserTwoFactor(xCSRFToken: String, browserTwoFactorSetupRequest: BrowserTwoFactorSetupRequest) = account {
        ResponseEntity.ok(site.read<BrowserTwoFactorSetup>(site.call("two-factor/setup", browserTwoFactorSetupRequest, it)))
    }

    override fun confirmBrowserTwoFactor(xCSRFToken: String, browserTwoFactorProof: BrowserTwoFactorProof) = account {
        ResponseEntity.ok(operations.confirmFactor(it, browserTwoFactorProof))
    }

    override fun rotateBrowserRecoveryCodes(xCSRFToken: String, browserTwoFactorProof: BrowserTwoFactorProof) = account {
        ResponseEntity.ok(site.read<BrowserTwoFactorRecoveryCodes>(site.call("two-factor/recovery-codes", browserTwoFactorProof, it)))
    }

    override fun disableBrowserTwoFactor(xCSRFToken: String, browserTwoFactorProof: BrowserTwoFactorProof) = account {
        site.call("two-factor/disable", browserTwoFactorProof, it, 204)
        noContent()
    }

    override fun prepareBrowserDeletion(xCSRFToken: String): ResponseEntity<Unit> = account(true) {
        val marker = request.cookieValue(DELETION_COOKIE)?.takeIf { value -> value.matches(NONCE) }
            ?: sessions.store.secrets.deletionMarker(it.hash)
        operations.deletions.renew(marker)
        ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, deletionCookie(marker)).build()
    }

    override fun requestBrowserDeletion(xCSRFToken: String, browserAccountDeletionRequest: BrowserAccountDeletionRequest) = account {
        ResponseEntity.accepted().body(operations.deletions.request(request.cookieValue(DELETION_COOKIE), it, browserAccountDeletionRequest))
    }

    override fun getBrowserDeletionStatus(xCSRFToken: String): ResponseEntity<BrowserDeletionStatus> {
        if (cookie()?.let(sessions::current) == true) throw ApiFailure(403, "ACCESS_DENIED")
        val marker = request.cookieValue(DELETION_COOKIE)?.takeIf { it.matches(NONCE) }
            ?: throw ApiFailure(403, "MISSING_BROWSER_RECEIPT")
        val response = ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, deletionCookie(marker))
        val status = operations.deletions.status(marker) { response.header(HttpHeaders.RETRY_AFTER, it.toString()) }
        return response.body(status)
    }

    private fun deletionCookie(marker: String) = hostCookie(DELETION_COOKIE, marker) + "; Max-Age=31536000"

    private fun activation(): ActivationOperations {
        if (cookie()?.let(sessions::current) == true) throw LoginConflict()
        return sessions.activation ?: throw ApiFailure(403, "ACCESS_DENIED")
    }

    override fun startBrowserActivation(xCSRFToken: String, browserActivationStart: BrowserActivationStart) =
        ResponseEntity.ok(activation().start(nonce(), browserActivationStart))

    override fun confirmBrowserActivation(
        xCSRFToken: String, browserActivationConfirmation: BrowserActivationConfirmation,
    ): ResponseEntity<Unit> {
        activation().confirm(nonce(), browserActivationConfirmation.code)
        return noContent()
    }

    @ExceptionHandler(ApiFailure::class)
    fun failure(failure: ApiFailure): ResponseEntity<BrowserError> {
        val response = ResponseEntity.status(failure.status)
        failure.delay?.let { response.header(HttpHeaders.RETRY_AFTER, it.coerceAtLeast(1).toString()) }
        return if (settings.live) response.body(BrowserError(failure.code)) else response.build()
    }

    @ExceptionHandler(LoginConflict::class)
    fun conflict() = failure(ApiFailure(409, "SESSION_CHANGED"))

    @ExceptionHandler(LoginDenied::class)
    fun denied(e: LoginDenied) = failure(ApiFailure(401, e.code))

    @ExceptionHandler(HttpMessageNotReadableException::class)
    fun malformed() = failure(invalid())

    @ExceptionHandler(SessionUnavailable::class, DataAccessException::class, TransactionException::class)
    fun unavailable(e: Exception) = failure(ApiFailure(503, "SERVICE_UNAVAILABLE", (e as? SessionUnavailable)?.retryAfterSeconds ?: 2))

    private companion object {
        val NONCE = Regex("[A-Za-z0-9_-]{43}")
    }
}
