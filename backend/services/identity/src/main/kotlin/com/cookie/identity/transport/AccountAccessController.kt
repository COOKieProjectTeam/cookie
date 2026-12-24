package com.cookie.identity.transport

import com.cookie.identity.config.IdentityLiveConfiguration
import com.cookie.identity.generated.api.AccountAccessApi
import com.cookie.identity.generated.model.AccountSession
import com.cookie.identity.generated.model.AccountSessions
import com.cookie.identity.generated.model.CurrentAccount
import com.cookie.identity.generated.model.DeletionReceipt
import com.cookie.identity.generated.model.DeletionStatusLookup
import com.cookie.identity.generated.model.IdentityConfig
import com.cookie.identity.generated.model.PasswordChange
import com.cookie.identity.generated.model.SessionRevocation
import com.cookie.identity.security.AccountManagement
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller

@Controller
class AccountAccessController(
    private val config: IdentityLiveConfiguration,
    private val management: AccountManagement,
    private val request: HttpServletRequest,
    private val clientIp: ClientIpResolver,
) : AccountAccessApi {
    override fun getIdentityConfig() = ok(IdentityConfig(config.russianDomainsOnly()))

    override fun getCurrentAccount() = management.account().let {
        ok(CurrentAccount(it.id, it.email, it.twoFactorEnabled))
    }

    override fun listAccountSessions() = ok(AccountSessions(management.listSessions().map {
        AccountSession(it.id, it.createdAt, it.lastActivityAt, it.expiresAt, it.current, it.deviceId)
    }))

    override fun changeAccountPassword(passwordChange: PasswordChange): ResponseEntity<Unit> {
        management.changePassword(passwordChange.currentPassword, passwordChange.newPassword,
            passwordChange.secondFactor, clientIp.resolve(request))
        return ResponseEntity.noContent().build()
    }

    override fun revokeAccountSessions(sessionRevocation: SessionRevocation): ResponseEntity<Unit> {
        management.revoke(sessionRevocation.currentPassword, sessionRevocation.secondFactor,
            sessionRevocation.sessionId, sessionRevocation.all == true, clientIp.resolve(request))
        return ResponseEntity.noContent().build()
    }

    override fun getAccountDeletionStatus(deletionStatusLookup: DeletionStatusLookup): ResponseEntity<DeletionReceipt> {
        val receipt = management.receipt(deletionStatusLookup.statusSecret, clientIp.resolve(request))
            ?: return ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build()
        return ok(DeletionReceipt(receipt.id, if (receipt.completedAt == null) DeletionReceipt.Status.DELETION_PENDING
            else DeletionReceipt.Status.DELETED, receipt.requestedAt, receipt.completedAt))
    }

    private fun <T : Any> ok(value: T): ResponseEntity<T> = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value)
}
