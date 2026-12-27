package com.cookie.mobile

import com.cookie.mobile.generated.api.AccountAccessApi
import com.cookie.mobile.generated.api.AuthApi
import com.cookie.mobile.generated.api.NotificationsApi
import com.cookie.mobile.generated.infrastructure.HttpResponse
import com.cookie.mobile.generated.model.AccountDeletionRequest
import com.cookie.mobile.generated.model.DeletionStatusLookup
import com.cookie.mobile.generated.model.EmailLoginRequest
import com.cookie.mobile.generated.model.Error as ApiError
import com.cookie.mobile.generated.model.RefreshTokenRequest
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.ResponseException
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** The sole process-scoped coordinator owns this device-only, atomic secure record. */
interface SecureSessionStore {
    suspend fun load(): SessionState
    suspend fun replace(state: SessionState)
}

class SessionState(
    val login: LocalLogin? = null,
    val deletions: Map<String, PendingDeletion> = emptyMap(),
) {
    init {
        require(deletions.all { (owner, pending) -> owner == pending.owner })
    }

    internal fun withLogin(next: LocalLogin?) = SessionState(next, deletions)
    internal fun withDeletion(pending: PendingDeletion) = SessionState(login, deletions + (pending.owner to pending))
    internal fun withoutDeletion(owner: String) = SessionState(login, deletions - owner)

    internal fun visibleDeletions(): Collection<PendingDeletion> =
        if (login == null) deletions.values else listOfNotNull(deletions[login.owner])
}

/** Absolute deadline shared by waiting coroutines and a restarted process. */
class RetryPause(val status: Int, val until: Instant) {
    internal fun check(now: Instant) {
        if (now >= until) return
        val remaining = until - now
        val whole = remaining.inWholeSeconds
        throw AuthFailure(status, if (whole.seconds < remaining) whole + 1 else whole)
    }
}

private fun AuthFailure.retryPause(now: Instant): RetryPause? =
    if ((status == 429 || status == 503) && retryAfterSeconds != null) {
        RetryPause(status, now + retryAfterSeconds.seconds)
    } else null

/** Persist the local generation across refresh and process restarts. Only a new login replaces it. */
class LocalLogin(
    val owner: String,
    val refresh: String,
    val generation: Uuid,
    val operationKey: String? = null,
    val retry: RetryPause? = null,
) {
    internal fun rotating(key: String, pause: RetryPause? = null) = LocalLogin(owner, refresh, generation, key, pause)
    internal fun rotated(successor: String) = LocalLogin(owner, successor, generation)
}

class PendingDeletion(
    val owner: String,
    val key: String,
    val statusSecret: String,
    val localId: Uuid = Uuid.random(),
    val retry: RetryPause? = null,
) {
    internal fun delayed(pause: RetryPause) = PendingDeletion(owner, key, statusSecret, localId, pause)
}

class Access internal constructor(val owner: String, val token: String, private val generation: Uuid) {
    internal fun belongsTo(login: LocalLogin?) =
        login != null && login.owner == owner && login.generation == generation
}

class LogoutResult(val serverRevoked: Boolean, val pushRemoved: Boolean)

class AuthFailure(val status: Int, val retryAfterSeconds: Long? = null, val code: String? = null) :
    Exception("Identity request failed")

private fun io.ktor.client.statement.HttpResponse.failure() = AuthFailure(
    status.value,
    headers.getAll(HttpHeaders.RetryAfter)?.singleOrNull()?.toLongOrNull()?.takeIf { it > 0 },
)

internal suspend fun HttpResponse<*>.requireSuccess() {
    if (!success) throw response.problem()
}

private suspend fun io.ktor.client.statement.HttpResponse.problem(): AuthFailure {
    val error = failure()
    val code = try {
        body<ApiError>().code.takeIf { it in setOf("SECOND_FACTOR_REQUIRED", "INVALID_CREDENTIALS",
            "INVALID_ACCESS_TOKEN", "EMAIL_DOMAIN_NOT_SUPPORTED", "INVALID_VERIFICATION_TOKEN") }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
    return AuthFailure(error.status, error.retryAfterSeconds, code)
}

internal suspend fun <T : Any> HttpResponse<T>.authBody(): T {
    if (!success) throw response.problem()
    return body()
}

internal suspend fun <T> authCall(operation: suspend () -> T): T = try {
    operation()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: AuthFailure) {
    throw failure
} catch (failure: ResponseException) {
    throw failure.response.problem()
} catch (_: Exception) {
    currentCoroutineContext().ensureActive()
    // Never propagate an HTTP exception with the original message, request or body.
    throw AuthFailure(0)
}

/**
 * Inject a shared, time-bounded HTTP client, a platform CSPRNG for the
 * 32-byte unpadded base64url capability, and an owner-scoped cache purge.
 * The UI schedules retries on connectivity changes, respecting Retry-After.
 */
class AuthCoordinator(
    private val baseUrl: String,
    private val client: HttpClient,
    private val store: SecureSessionStore,
    private val newStatusSecret: () -> String,
    private val clock: Clock = Clock.System,
    private val clearPrivateState: suspend (String) -> Unit,
) {
    private val gate = Mutex()
    private val api = AuthApi(baseUrl, client)
    private var memory: Access? = null
    private var validUntil = 0L

    suspend fun login(email: String, password: String, device: String?, factor: String? = null): Access =
        gate.withLock {
            val state = store.load()
            check(state.login == null) { "Sign out before switching accounts" }
            val result = authCall { api.loginWithEmail(EmailLoginRequest(email, password, device, factor)).authBody() }
            val login = LocalLogin(result.user.id, result.refreshToken, generation = Uuid.random())
            store.replace(state.withLogin(login))
            remember(login, result.accessToken, result.accessTokenExpiresIn)
        }

    /** Pass the Access instance of a rejected request. Concurrent 401s share one rotation. */
    suspend fun access(rejected: Access? = null): Access = gate.withLock {
        val state = store.load()
        val login = state.login ?: throw AuthFailure(401)
        if (rejected != null && !rejected.belongsTo(login)) throw AuthFailure(401)
        val current = memory
        if (current != null && current !== rejected && current.belongsTo(login) &&
            login.operationKey == null && validUntil > clock.now().epochSeconds
        ) return@withLock current

        login.retry?.check(clock.now())
        val key = login.operationKey ?: Uuid.random().toString().also {
            store.replace(state.withLogin(login.rotating(it)))
        }
        memory = null
        val tokens = try {
            authCall { api.refreshSession(key, RefreshTokenRequest(login.refresh)).authBody() }
        } catch (failure: AuthFailure) {
            if (failure.status == 401) forget(login.owner, state)
            failure.retryPause(clock.now())?.let { store.replace(state.withLogin(login.rotating(key, it))) }
            throw failure
        }
        val successor = login.rotated(tokens.refreshToken)
        store.replace(state.withLogin(successor))
        remember(successor, tokens.accessToken, tokens.accessTokenExpiresIn)
    }

    /** Clear local credentials even if the network is down. Never reuse another user's push ID. */
    suspend fun logout(pushRegistrationId: String? = null): LogoutResult = gate.withLock {
        val state = store.load()
        val login = state.login ?: return@withLock LogoutResult(false, pushRegistrationId == null)
        val cached = memory?.takeIf {
            it.belongsTo(login) && login.operationKey == null && validUntil > clock.now().epochSeconds
        }
        // Persist the logout decision before network IO. A rotation performed only
        // for push cleanup must never restore the locally signed-out account.
        forget(login.owner, state)
        var refresh = login.refresh
        val removed = pushRegistrationId == null || confirmed {
            login.retry?.check(clock.now())
            val token = cached?.token ?: api.refreshSession(
                login.operationKey ?: Uuid.random().toString(), RefreshTokenRequest(refresh),
            ).authBody().also { refresh = it.refreshToken }.accessToken
            val notifications = NotificationsApi(baseUrl, client)
            notifications.setBearerToken(token)
            notifications.unregisterDeviceByRegistrationId(pushRegistrationId).requireSuccess()
        }
        val revoked = confirmed { api.logout(RefreshTokenRequest(refresh)).requireSuccess() }
        LogoutResult(revoked, removed)
    }

    /** A late completion may clear a refreshed session, but never a subsequent login for the same owner. */
    suspend fun credentialsChanged(access: Access) = gate.withLock {
        val state = store.load()
        if (access.belongsTo(state.login)) forget(access.owner, state)
    }

    suspend fun requestDeletion(access: Access, password: String, factor: String? = null) = gate.withLock {
        val state = store.load()
        if (memory !== access || !access.belongsTo(state.login)) throw AuthFailure(401)
        val pending = state.deletions[access.owner]
            ?: PendingDeletion(access.owner, Uuid.random().toString(), newStatusSecret()).also {
                require(Regex("[A-Za-z0-9_-]{43}").matches(it.statusSecret))
                store.replace(state.withDeletion(it))
            }
        pending.retry?.check(clock.now())
        val authorized = AuthApi(baseUrl, client)
        authorized.setBearerToken(access.token)
        val accepted = try {
            authCall {
                authorized.requestAccountDeletion(pending.key,
                    AccountDeletionRequest(password, factor, pending.statusSecret)).authBody()
            }
        } catch (failure: AuthFailure) {
            failure.retryPause(clock.now())?.let { store.replace(state.withDeletion(pending.delayed(it))) }
            throw failure
        }
        val next = if (accepted.statusAvailable == false) state.withoutDeletion(access.owner)
            else state.withDeletion(pending)
        forget(access.owner, next)
        accepted
    }

    /** Local handles only. They are distinct from account IDs, server IDs, idempotency keys and secrets. */
    suspend fun deletionReceipts(): List<Uuid> = gate.withLock {
        store.load().visibleDeletions().map { it.localId }
    }

    /** A missing or ambiguous local selection makes no request. HTTP 404 is inconclusive. */
    suspend fun deletionStatus(localId: Uuid? = null) = gate.withLock {
        val state = store.load()
        val pending = state.visibleDeletions().singleOrNull { localId == null || localId == it.localId }
            ?: return@withLock null
        val receipt = authCall {
            AccountAccessApi(baseUrl, client).getAccountDeletionStatus(DeletionStatusLookup(pending.statusSecret)).authBody()
        }
        if (state.login != null) forget(pending.owner, state)
        receipt
    }

    suspend fun forgetReceipt(localId: Uuid) = gate.withLock {
        val state = store.load()
        val pending = state.visibleDeletions().singleOrNull { it.localId == localId } ?: return@withLock
        store.replace(state.withoutDeletion(pending.owner))
    }

    private suspend fun forget(owner: String, state: SessionState) {
        memory = null
        store.replace(state.withLogin(null))
        clearPrivateState(owner)
    }

    private fun remember(login: LocalLogin, bearer: String, seconds: Int): Access {
        validUntil = clock.now().epochSeconds + seconds - 30
        return Access(login.owner, bearer, login.generation).also { memory = it }
    }

    private suspend fun confirmed(action: suspend () -> Unit): Boolean = try {
        authCall(action)
        true
    } catch (_: AuthFailure) {
        false
    }
}
