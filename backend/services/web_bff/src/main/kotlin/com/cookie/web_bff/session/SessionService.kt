package com.cookie.web_bff.session

import org.springframework.scheduling.annotation.Scheduled
import java.security.GeneralSecurityException

class SessionService(
    private val store: SessionStore,
    private val identity: IdentitySessions,
    private val enabled: Boolean,
) {
    fun login(email: String, password: String): String {
        if (!enabled) throw LoginDenied()
        return store.create(identity.login(email, password))
    }

    fun current(cookie: String): Boolean {
        if (!enabled) return false
        // Let normal parallel requests share the rotation, but don't pin request threads on a lost lease.
        repeat(5) { attempt ->
            when (val state = store.access(cookie)) {
                SessionStore.Access.Missing -> return false
                SessionStore.Access.Valid -> return true
                SessionStore.Access.Busy -> if (attempt < 4) Thread.sleep(25L shl attempt)
                is SessionStore.Claim -> return rotate(state)
            }
        }
        throw SessionUnavailable(1)
    }

    private fun rotate(claim: SessionStore.Claim): Boolean {
        val pair = try {
            identity.refresh(store.token(claim), store.key(claim))
        } catch (_: LoginDenied) {
            store.discard(claim)
            return false
        } catch (failure: SessionUnavailable) {
            store.postpone(claim, failure.retryAfterSeconds)
            throw failure
        }
        return store.complete(claim, pair)
    }

    fun logout(cookie: String) {
        store.revoke(cookie)?.let(::deliverLogout)
    }

    private fun deliverLogout(claim: SessionStore.Claim) {
        try {
            identity.logout(store.token(claim))
        } catch (failure: SessionUnavailable) {
            store.postpone(claim, failure.retryAfterSeconds)
            return
        } catch (_: LoginDenied) {
            // Terminal: no active upstream family.
        } catch (_: GeneralSecurityException) {
            // Keep the tombstone if the replica is missing the correct key.
            store.postpone(claim, 60)
            return
        }
        store.discard(claim)
    }

    @Scheduled(fixedDelay = 30_000)
    fun maintain() {
        store.purgeExpired()
        repeat(32) {
            deliverLogout(store.takeLogout() ?: return)
        }
    }
}
