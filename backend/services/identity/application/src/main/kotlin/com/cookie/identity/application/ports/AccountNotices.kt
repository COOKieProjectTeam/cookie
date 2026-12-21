package com.cookie.identity.application.ports

import com.cookie.identity.domain.CanonicalEmail
import java.time.Instant

/** A notice joins the protected operation's outbox transaction. */
interface AccountNotices {
    fun login(email: CanonicalEmail, now: Instant)
    fun passwordChanged(email: CanonicalEmail, now: Instant)
    fun factorChanged(email: CanonicalEmail, now: Instant)
}
