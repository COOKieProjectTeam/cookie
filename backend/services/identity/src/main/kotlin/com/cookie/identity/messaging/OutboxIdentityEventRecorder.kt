package com.cookie.identity.messaging

import com.cookie.identity.application.EmailChallenge
import com.cookie.identity.application.ports.AccountNotices
import com.cookie.identity.application.ports.AccountRepository
import com.cookie.identity.application.ports.EmailActionMail
import com.cookie.identity.application.ports.IdGenerator
import com.cookie.identity.application.ports.IdentityEventRecorder
import com.cookie.identity.domain.LocaleTag
import com.cookie.identity.domain.AccountActivated
import com.cookie.identity.domain.AccountDeletionRequested
import com.cookie.identity.domain.CanonicalEmail
import com.cookie.identity.persistence.JdbcOutboxRepository
import com.cookie.identity.security.NotificationPayloadEncryptor
import com.cookie.identity.security.VerificationDelivery
import com.cookie.platform.web.RequestIdFilter
import org.slf4j.MDC
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.time.Instant
import java.util.UUID

@Component
class OutboxIdentityEventRecorder(
    private val outbox: JdbcOutboxRepository,
    private val encryptor: NotificationPayloadEncryptor,
    private val objectMapper: ObjectMapper,
    private val ids: IdGenerator,
    private val accounts: AccountRepository,
) : IdentityEventRecorder, AccountNotices, EmailActionMail {
    override fun verificationRequested(
        registrationAttemptId: UUID,
        email: CanonicalEmail,
        locale: LocaleTag?,
        rawToken: String,
        expiresAt: Instant,
        now: Instant,
    ) {
        val encryptedPayload = encryptor.encrypt(
            VerificationDelivery(registrationAttemptId, email.value, locale, rawToken, expiresAt),
        )
        recordEmail(ids.next(), "registration_attempt", registrationAttemptId, encryptedPayload, expiresAt, now)
    }

    override fun sendCode(challenge: EmailChallenge, code: String) {
        val eventId = challenge.receipt.id
        val expiresAt = challenge.receipt.expiresAt
        val encrypted = encryptor.encryptAction(
            eventId, challenge.email.value, challenge.locale, challenge.purpose.name.lowercase(), code, expiresAt,
        )
        recordEmail(eventId, "email_action", eventId, encrypted, expiresAt, challenge.issuedAt)
        challenge.owner?.let { outbox.rememberEmailOwner(eventId, it) }
    }

    override fun login(email: CanonicalEmail, now: Instant) = notice("login", email, now)

    override fun passwordChanged(email: CanonicalEmail, now: Instant) = notice("password_changed", email, now)

    override fun factorChanged(email: CanonicalEmail, now: Instant) = notice("factor_changed", email, now)

    override fun emailChanged(ownerId: UUID, oldEmail: CanonicalEmail, now: Instant) =
        notice("email_changed", oldEmail, now, ownerId)

    private fun notice(
        action: String,
        email: CanonicalEmail,
        now: Instant,
        ownerId: UUID = checkNotNull(accounts.findByEmail(email)).id,
    ) {
        val eventId = ids.next()
        val expiresAt = now.plusSeconds(86_400)
        val encrypted = encryptor.encryptAction(eventId, email.value, null, action, null, expiresAt)
        recordEmail(eventId, "email_action", eventId, encrypted, expiresAt, now)
        outbox.rememberEmailOwner(eventId, ownerId)
    }

    private fun recordEmail(
        eventId: UUID,
        aggregateType: String,
        aggregateId: UUID,
        encryptedPayload: String,
        expiresAt: Instant,
        now: Instant,
    ) {
        val payload = objectMapper.createObjectNode()
            .put("template", "EMAIL_VERIFICATION")
            .put("encryptedPayload", encryptedPayload)
            .put("expiresAt", expiresAt.toString())
        outbox.insert(
            eventId = eventId,
            eventType = "notification.email.requested",
            eventVersion = 1,
            aggregateType = aggregateType,
            aggregateId = aggregateId.toString(),
            payloadJson = objectMapper.writeValueAsString(payload),
            occurredAt = now,
            correlationId = correlationId(),
            causationId = null,
            traceId = traceId(),
        )
    }

    override fun accountActivated(event: AccountActivated) {
        val metadata = objectMapper.createObjectNode()
            .put("registeredWith", "email")
            .put("createdAt", event.registeredAt.toString())
        event.locale?.let { metadata.put("locale", it.value) }
        val payload = objectMapper.createObjectNode()
            .put("userId", event.accountId.toString())
            .set("accountMetadata", metadata)
        outbox.insert(
            eventId = ids.next(),
            eventType = "account.activated",
            eventVersion = 1,
            aggregateType = "account",
            aggregateId = event.accountId.toString(),
            payloadJson = objectMapper.writeValueAsString(payload),
            occurredAt = event.activatedAt,
            correlationId = correlationId(),
            causationId = null,
            traceId = traceId(),
        )
    }

    override fun accountDeletionRequested(event: AccountDeletionRequested) {
        val eventId = ids.next()
        outbox.rememberDeletionEvent(event.deletionRequestId, eventId)
        val payload = objectMapper.createObjectNode()
            .put("accountId", event.accountId.toString())
            .put("deletionRequestId", event.deletionRequestId.toString())
            .put("requestedAt", event.requestedAt.toString())
        outbox.insert(
            eventId = eventId,
            eventType = "account.deletion.requested",
            eventVersion = 1,
            aggregateType = "account",
            aggregateId = event.accountId.toString(),
            payloadJson = objectMapper.writeValueAsString(payload),
            occurredAt = event.requestedAt,
            correlationId = correlationId(),
            causationId = null,
            traceId = traceId(),
        )
    }

    private fun correlationId(): UUID? = MDC.get(RequestIdFilter.REQUEST_ID_MDC)
        ?.let { runCatching { UUID.fromString(it) }.getOrNull() }

    private fun traceId(): String? = MDC.get(TRACE_ID_MDC)?.take(MAX_TRACE_ID_LENGTH)

    private companion object {
        const val TRACE_ID_MDC = "traceId"
        const val MAX_TRACE_ID_LENGTH = 128
    }
}
