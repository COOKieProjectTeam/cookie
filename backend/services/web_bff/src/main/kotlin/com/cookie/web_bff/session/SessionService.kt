package com.cookie.web_bff.session

import org.springframework.scheduling.annotation.Scheduled

class SessionService(
    internal val store: SessionStore,
    private val identity: IdentitySessions,
    private val enabled: Boolean,
) {
    internal val account = (identity as? SiteIdentity)?.let { AccountOperations(store, it) }
    internal val activation = (identity as? OwnerSessions)?.let { ActivationOperations(store, it) }

    fun anonymousNonce(existing: String?): String =
        if (enabled) store.intents.prepare(existing) else existing ?: randomId()

    fun login(email: String, password: String, nonce: String): String = login(email, password, nonce, null)

    fun login(email: String, password: String, nonce: String, factor: String?): String {
        if (!enabled) throw LoginDenied()
        val attempt = store.intents.claim(nonce)
        val pair = try {
            if (identity is LiveSessions) identity.signIn(email, password, factor) else identity.login(email, password)
        } catch (rejected: ApiFailure) {
            if (rejected.status < 500) store.intents.release(attempt)
            throw rejected
        } catch (rejected: LoginDenied) {
            store.intents.release(attempt)
            throw rejected
        }
        val result = try {
            store.intents.finish(attempt, pair, store)
        } catch (failure: Exception) {
            // The upstream may already have issued a session before local persistence failed.
            if (identity is LiveSessions) runCatching { identity.logout(pair.refresh) }
            throw failure
        }
        result.revocation?.let(::deliverLogout)
        return result.cookie ?: throw LoginConflict()
    }

    fun current(cookie: String): Boolean {
        if (identity !is LiveSessions) return local(cookie)
        return authorized(cookie, checkLive = true) != null
    }

    internal fun authorized(cookie: String?, checkLive: Boolean = false): AuthorizedSession? {
        if (cookie == null || identity !is LiveSessions) return null
        repeat(3) {
            if (!local(cookie)) return null
            val snapshot = store.snapshot(cookie) ?: return@repeat
            if ((!checkLive && identity !is OwnerSessions) || identity.active(snapshot)) {
                if (store.snapshot(cookie)?.token == snapshot.token) return snapshot
            } else if (store.invalidate(snapshot)) return null
        }
        throw SessionUnavailable()
    }

    private fun local(cookie: String): Boolean {
        if (!enabled) return false
        // Let normal parallel requests share the rotation, but don't pin request threads on a lost lease.
        repeat(5) { attempt ->
            when (val state = store.access(cookie, identity is LiveSessions)) {
                SessionStore.Access.Missing -> return false
                SessionStore.Access.Valid -> return true
                SessionStore.Access.Busy -> if (attempt < 4) Thread.sleep(25L shl attempt)
                is SessionStore.Claim -> rotate(state)?.let { return it }
            }
        }
        throw SessionUnavailable(1)
    }

    // A lost fence means the winner's state must be read again before allowing another login.
    private fun rotate(claim: SessionStore.Claim): Boolean? {
        val pair = try {
            identity.refresh(store.token(claim), store.key(claim))
        } catch (_: LoginDenied) {
            return if (store.discard(claim)) false else null
        } catch (failure: SessionUnavailable) {
            store.postpone(claim, failure.retryAfterSeconds)
            throw failure
        }
        return if (store.complete(claim, pair)) true else null
    }

    fun logout(cookie: String?, nonce: String? = null) {
        store.revoke(cookie, nonce, identity is LiveSessions)?.let(::deliverLogout)
    }

    private fun deliverLogout(claim: SessionStore.Claim) {
        try {
            identity.logout(store.token(claim))
        } catch (failure: SessionUnavailable) {
            store.postpone(claim, failure.retryAfterSeconds)
            return
        } catch (_: LoginDenied) {
            // Terminal: no active upstream family.
        }
        store.discard(claim)
    }

    @Scheduled(fixedDelay = 30_000)
    fun maintain() {
        store.purgeExpired()
        account?.deletions?.purgeExpiredLimits()
        repeat(32) {
            deliverLogout(store.takeLogout(identity is LiveSessions) ?: return)
        }
    }
}
