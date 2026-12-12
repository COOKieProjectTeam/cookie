package com.cookie.notification.delivery

import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Contains only ciphertext for email. Never log delivery data or provider targets. */
class DeliveryJob(
    val id: UUID, val channel: String, val userId: UUID?, val deviceId: UUID?, val registrationAttemptId: UUID?,
    val kind: String, val locale: String, val encryptedPayload: String?, val expiresAt: Instant, val occurrenceId: UUID?,
    val attemptCount: Int, val leaseToken: UUID,
    /** Retryable provider failures only; queue claims and technical deferrals do not consume this budget. */
    val providerFailureCount: Int = 0,
) {
    fun withExpiry(expiry: Instant) = DeliveryJob(id,channel,userId,deviceId,registrationAttemptId,kind,locale,
        encryptedPayload,expiry,occurrenceId,attemptCount,leaseToken,providerFailureCount)
    override fun toString(): String = "DeliveryJob(id=$id,channel=$channel,kind=$kind)"
}

class PushTarget(val deviceId: UUID, val platform: String, val token: String, val revision: Instant,
                 val locale: String = "ru", val quietUntil: Instant? = null,
                 val nextWaterSubmissionAt: Instant? = null, val deliveryExpiresAt: Instant? = null) {
    override fun toString(): String = "PushTarget(deviceId=$deviceId,platform=$platform,token=[redacted])"
}

sealed interface ProviderResult {
    data class Accepted(val messageId: String? = null) : ProviderResult
    data class Retry(val code: String, val minimumDelay: Duration = Duration.ofSeconds(10)) : ProviderResult
    data class Failed(val code: String, val invalidDevice: Boolean = false) : ProviderResult
    data class Unavailable(val code: String) : ProviderResult
    data object Unknown : ProviderResult
}

fun interface PushSender {
    /** A false guard means the caller already handled the job. Skip HTTP and return no provider outcome. */
    fun send(job: DeliveryJob, target: PushTarget, beforeSubmission: () -> Boolean): ProviderResult?
    fun send(job: DeliveryJob, target: PushTarget): ProviderResult = checkNotNull(send(job, target) { true })
}

interface DeliveryRepository {
    fun claim(limit: Int): List<DeliveryJob>
    fun beginSmtpSubmission(job: DeliveryJob): Boolean
    fun heartbeat(job: DeliveryJob): Boolean
    fun currentPushTarget(job: DeliveryJob): PushTarget?
    /** True for a handled or deferred claim. False means the target is no longer eligible. */
    fun withPushSubmission(job: DeliveryJob, submit: (PushTarget) -> Unit): Boolean
    fun markPushSubmission(job: DeliveryJob)
    fun invalidateDevice(target: PushTarget)
    /** Records a provider failure atomically with the fenced outcome when [providerFailure] is true. */
    fun finish(job: DeliveryJob, status: String, code: String, providerId: String? = null, providerFailure: Boolean = false)
    fun retry(job: DeliveryJob, code: String, delay: Duration, providerFailure: Boolean = false)
    fun maintain()
}
