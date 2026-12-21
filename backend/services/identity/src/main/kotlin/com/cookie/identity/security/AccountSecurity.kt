package com.cookie.identity.security

import com.cookie.identity.application.InvalidAccessTokenException
import com.cookie.identity.application.VerifiedAccessToken
import com.cookie.identity.application.ports.AccessTokenVerifier
import com.cookie.identity.application.ports.AccountRepository
import com.cookie.identity.application.ports.CurrentTimeProvider
import com.cookie.identity.domain.AccountStatus
import com.cookie.identity.persistence.JdbcRefreshFamilyRepository
import com.cookie.identity.persistence.requireActiveTransaction
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpHeaders
import org.springframework.stereotype.Component
import java.util.UUID

/** Account management requires a live session in addition to the signed access token. */
@Component
class AccountSecurity(
    private val request: HttpServletRequest,
    private val tokens: AccessTokenVerifier,
    private val clock: CurrentTimeProvider,
    private val accounts: AccountRepository,
    private val families: JdbcRefreshFamilyRepository,
) {
    fun bearer(): String {
        val value = request.getHeaders(HttpHeaders.AUTHORIZATION).toList().singleOrNull()
            ?: throw InvalidAccessTokenException()
        if (!value.startsWith("Bearer ", ignoreCase = true)) throw InvalidAccessTokenException()
        return value.drop(7).takeIf { it.isNotBlank() && it.none(Char::isWhitespace) }
            ?: throw InvalidAccessTokenException()
    }

    fun requireActive(rawToken: String): UUID = requireSession(rawToken).accountId

    fun requireSession(rawToken: String): VerifiedAccessToken {
        requireActiveTransaction("Validate account session")
        val verified = tokens.verify(rawToken, clock.now())
        if (accounts.findByIdForUpdate(verified.accountId)?.status != AccountStatus.ACTIVE) {
            throw InvalidAccessTokenException()
        }
        val sid = verified.sid ?: throw InvalidAccessTokenException()
        if (!families.isActiveSession(verified.accountId, sid)) throw InvalidAccessTokenException()
        return verified
    }
}
