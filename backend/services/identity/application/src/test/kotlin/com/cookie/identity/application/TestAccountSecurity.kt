package com.cookie.identity.application

import com.cookie.identity.application.ports.AccountNotices
import com.cookie.identity.application.ports.SecondFactorGate
import com.cookie.identity.domain.CanonicalEmail
import java.time.Instant
import java.util.UUID

internal object UnenrolledAccount : SecondFactorGate {
    override fun isEnabled(accountId: UUID) = false
    override fun requireValid(accountId: UUID, code: String?, now: Instant) = Unit
}

internal object TestAccountNotices : AccountNotices {
    override fun login(email: CanonicalEmail, now: Instant) = Unit
    override fun passwordChanged(email: CanonicalEmail, now: Instant) = Unit
    override fun factorChanged(email: CanonicalEmail, now: Instant) = Unit
}
