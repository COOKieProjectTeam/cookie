package com.cookie.identity.application.ports

import com.cookie.identity.application.EmailChallenge
import com.cookie.identity.application.EmailPurpose
import com.cookie.identity.domain.CanonicalEmail
import java.time.Instant
import java.util.UUID

interface EmailChallengeStore {
    fun version(accountId: UUID): Long
    fun issue(challenge: EmailChallenge)
    fun claimAttempt(id: UUID, purpose: EmailPurpose, changeOwner: UUID? = null): EmailChallenge?
    fun lockForCompletion(challenge: EmailChallenge)
    fun abandonLegacyAttempts(email: CanonicalEmail, now: Instant)
    fun replaceCredential(challenge: EmailChallenge, passwordHash: String?)
}

interface EmailActionMail {
    fun sendCode(challenge: EmailChallenge, code: String)
    fun emailChanged(ownerId: UUID, oldEmail: CanonicalEmail, now: Instant)
}
