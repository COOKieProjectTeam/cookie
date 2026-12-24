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
import kotlin.uuid.Uuid

/** The sole process-scoped coordinator owns this device-only, atomic secure record. */
interface SecureSessionStore {
    suspend fun load(): SessionState
    suspend fun replace(state: SessionState)
}

class SessionState(val login: LocalLogin? = null, val deletion: PendingDeletion? = null)

/** Persist the local generation across refresh and process restarts. Only a new login replaces it. */
class LocalLogin(
    val owner: String,
    val refresh: String,
    val generation: Uuid,
    val operationKey: String? = null,
) {
    internal fun rotating(key: String) = LocalLogin(owner, refresh, generation, key)
    internal fun rotated(successor: String) = LocalLogin(owner, successor, generation)
}

class PendingDeletion(val owner: String, val key: String, val statusSecret: String)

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
            store.replace(SessionState(login, state.deletion))
            remember(login, result.accessToken, result.accessTokenExpiresIn)
        }

    /** Pass the Access instance of a rejected request. Concurrent 401s share one rotation. */
    suspend fun access(rejected: Access? = null): Access = gate.withLock {
        val state = store.load()
        val login = state.login ?: throw AuthFailure(401)
        if (rejected != null && !rejected.belongsTo(login)) throw AuthFailure(401)
        val current = memory
        if (current != null && current !== rejected && current.belongsTo(login) &&
            login.operationKey == null && validUntil > Clock.System.now().epochSeconds
        ) return@withLock current

        val key = login.operationKey ?: Uuid.random().toString().also {
            store.replace(SessionState(login.rotating(it), state.deletion))
        }
        memory = null
        val tokens = try {
            authCall { api.refreshSession(key, RefreshTokenRequest(login.refresh)).authBody() }
        } catch (failure: AuthFailure) {
            if (failure.status == 401) forget(login.owner, state.deletion)
            throw failure
        }
        val successor = login.rotated(tokens.refreshToken)
        store.replace(SessionState(successor, state.deletion))
        remember(successor, tokens.accessToken, tokens.accessTokenExpiresIn)
    }

    /** Clear local credentials even if the network is down. Never reuse another user's push ID. */
    suspend fun logout(pushRegistrationId: String? = null): LogoutResult = gate.withLock {
        val state = store.load()
        val login = state.login ?: return@withLock LogoutResult(false, pushRegistrationId == null)
        val cached = memory?.takeIf {
            it.belongsTo(login) && login.operationKey == null && validUntil > Clock.System.now().epochSeconds
        }
        // Persist the logout decision before network IO. A rotation performed only
        // for push cleanup must never restore the locally signed-out account.
        forget(login.owner, state.deletion)
        var refresh = login.refresh
        val removed = pushRegistrationId == null || confirmed {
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
        if (access.belongsTo(state.login)) forget(access.owner, state.deletion)
    }

    suspend fun requestDeletion(access: Access, password: String, factor: String? = null) = gate.withLock {
        val state = store.load()
        if (memory !== access || !access.belongsTo(state.login)) throw AuthFailure(401)
        val pending = state.deletion?.takeIf { it.owner == access.owner }
            ?: PendingDeletion(access.owner, Uuid.random().toString(), newStatusSecret()).also {
                require(Regex("[A-Za-z0-9_-]{43}").matches(it.statusSecret))
                store.replace(SessionState(state.login, it))
            }
        val authorized = AuthApi(baseUrl, client)
        authorized.setBearerToken(access.token)
        val accepted = authCall {
            authorized.requestAccountDeletion(pending.key,
                AccountDeletionRequest(password, factor, pending.statusSecret)).authBody()
        }
        forget(access.owner, pending.takeUnless { accepted.statusAvailable == false })
        accepted
    }

    /** 404 means unconfirmed or expired. It must not be interpreted as a completed deletion. */
    suspend fun deletionStatus() = gate.withLock {
        val state = store.load()
        val pending = state.deletion ?: return@withLock null
        if (state.login != null && state.login.owner != pending.owner) return@withLock null
        val receipt = authCall {
            AccountAccessApi(baseUrl, client).getAccountDeletionStatus(DeletionStatusLookup(pending.statusSecret)).authBody()
        }
        if (state.login != null) forget(pending.owner, pending)
        receipt
    }

    suspend fun forgetReceipt() = gate.withLock {
        val state = store.load()
        store.replace(SessionState(state.login))
    }

    private suspend fun forget(owner: String, pending: PendingDeletion?) {
        memory = null
        store.replace(SessionState(deletion = pending))
        clearPrivateState(owner)
    }

    private fun remember(login: LocalLogin, bearer: String, seconds: Int): Access {
        validUntil = Clock.System.now().epochSeconds + seconds - 30
        return Access(login.owner, bearer, login.generation).also { memory = it }
    }

    private suspend fun confirmed(action: suspend () -> Unit): Boolean = try {
        authCall(action)
        true
    } catch (_: AuthFailure) {
        false
    }
}
