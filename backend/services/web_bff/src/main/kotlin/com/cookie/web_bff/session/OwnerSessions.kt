package com.cookie.web_bff.session

import com.cookie.web_bff.generated.browser.model.BrowserActivationSetup
import com.cookie.web_bff.generated.browser.model.BrowserActivationStart
import java.sql.Timestamp
import java.util.UUID

interface OwnerSessions : LiveSessions {
    class Start(val id: UUID, val setup: BrowserActivationSetup)
    fun start(input: BrowserActivationStart): Start
    fun confirm(id: UUID, code: String)
}

internal class ActivationOperations(private val store: SessionStore, private val owners: OwnerSessions) {
    fun start(nonce: String, input: BrowserActivationStart): BrowserActivationSetup {
        val hash = store.secrets.hash(nonce) ?: throw LoginConflict()
        // Reserve before calling Identity. The reservation alone cannot confirm a factor.
        val reservation = randomId()
        val claimed = store.db.update(
            """INSERT INTO web_bff.activations(nonce_hash,activation_cipher,expires_at)
               SELECT nonce_hash, ?, clock_timestamp()+interval '20 seconds' FROM web_bff.login_intents
               WHERE nonce_hash=? AND expires_at>clock_timestamp() AND claimed_at IS NULL
               ON CONFLICT(nonce_hash) DO UPDATE SET activation_cipher=excluded.activation_cipher,
                 expires_at=excluded.expires_at WHERE activations.expires_at<=clock_timestamp()""",
            reservation.toByteArray(), hash,
        )
        if (claimed == 0) throw LoginConflict()
        val started = try { owners.start(input) } catch (failure: Exception) {
            store.db.update("DELETE FROM web_bff.activations WHERE nonce_hash=? AND activation_cipher=?",
                hash, reservation.toByteArray())
            throw failure
        }
        val updated = store.db.update(
            """UPDATE web_bff.activations SET activation_cipher=?,expires_at=?
               WHERE nonce_hash=? AND activation_cipher=? AND expires_at>clock_timestamp()""",
            store.secrets.seal(hash, "activation", started.id.toString()),
            Timestamp.from(started.setup.expiresAt.toInstant()), hash, reservation.toByteArray(),
        )
        if (updated != 1) throw LoginConflict()
        return started.setup
    }

    fun confirm(nonce: String, code: String) {
        val hash = store.secrets.hash(nonce) ?: throw LoginConflict()
        val cipher = store.db.query(
            """SELECT activation_cipher FROM web_bff.activations WHERE nonce_hash=?
               AND expires_at>clock_timestamp() AND octet_length(activation_cipher)>43""",
            { rs, _ -> rs.getBytes(1) }, hash,
        ).singleOrNull() ?: throw LoginConflict()
        owners.confirm(UUID.fromString(store.secrets.open(hash, "activation", cipher)), code)
        store.db.update("DELETE FROM web_bff.activations WHERE nonce_hash=? AND activation_cipher=?", hash, cipher)
    }
}
