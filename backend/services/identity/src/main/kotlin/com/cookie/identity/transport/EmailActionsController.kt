package com.cookie.identity.transport

import com.cookie.identity.application.EmailActions
import com.cookie.identity.application.EmailPurpose
import com.cookie.identity.application.EmailReceipt
import com.cookie.identity.generated.api.EmailActionsApi
import com.cookie.identity.generated.model.EmailChallengeReceipt
import com.cookie.identity.generated.model.EmailChallengeStart
import com.cookie.identity.generated.model.EmailChangeCompletion
import com.cookie.identity.generated.model.EmailChangeStart
import com.cookie.identity.generated.model.EmailSignupCompletion
import com.cookie.identity.generated.model.PasswordResetCompletion
import com.cookie.identity.security.AccountSecurity
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import java.time.ZoneOffset

@Controller
class EmailActionsController(
    private val actions: EmailActions,
    private val security: AccountSecurity,
    private val request: HttpServletRequest,
    private val clientIpResolver: ClientIpResolver,
) : EmailActionsApi {
    override fun startEmailSignup(emailChallengeStart: EmailChallengeStart): ResponseEntity<EmailChallengeReceipt> =
        accepted(actions.request(EmailPurpose.SIGNUP, emailChallengeStart.email, emailChallengeStart.locale, ip()))

    override fun startPasswordReset(emailChallengeStart: EmailChallengeStart): ResponseEntity<EmailChallengeReceipt> =
        accepted(actions.request(EmailPurpose.RESET, emailChallengeStart.email, emailChallengeStart.locale, ip()))

    override fun startEmailChange(emailChangeStart: EmailChangeStart): ResponseEntity<EmailChallengeReceipt> =
        with(emailChangeStart) {
            accepted(actions.requestChange(security.bearer(), email, locale, currentPassword, secondFactor, ip()))
        }

    override fun completeEmailSignup(emailSignupCompletion: EmailSignupCompletion): ResponseEntity<Unit> =
        with(emailSignupCompletion) {
            actions.completeSignup(challengeId, code, newPassword, ip())
            completed()
        }

    override fun completePasswordReset(passwordResetCompletion: PasswordResetCompletion): ResponseEntity<Unit> =
        with(passwordResetCompletion) {
            actions.completeReset(challengeId, code, newPassword, secondFactor, ip())
            completed()
        }

    override fun completeEmailChange(emailChangeCompletion: EmailChangeCompletion): ResponseEntity<Unit> =
        with(emailChangeCompletion) {
            actions.completeChange(security.bearer(), challengeId, code, ip())
            completed()
        }

    private fun accepted(receipt: EmailReceipt): ResponseEntity<EmailChallengeReceipt> =
        ResponseEntity.accepted().cacheControl(CacheControl.noStore())
            .body(EmailChallengeReceipt(challengeId = receipt.id, expiresAt = receipt.expiresAt.atOffset(ZoneOffset.UTC)))

    private fun completed(): ResponseEntity<Unit> = ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build()
    private fun ip(): String = clientIpResolver.resolve(request)
}
