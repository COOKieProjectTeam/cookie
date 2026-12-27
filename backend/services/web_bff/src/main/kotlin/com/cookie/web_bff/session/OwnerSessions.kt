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
        store.tx.executeWithoutResult {
            // Serialize on the same row as LoginIntents.claim. An old nonce needs enough
            // remaining time for the bounded start request and Identity's ten-minute setup.
            if (store.db.update(
                """UPDATE web_bff.login_intents
                   SET expires_at=greatest(expires_at,clock_timestamp()+interval '15 minutes')
                   WHERE nonce_hash=? AND expires_at>clock_timestamp() AND claimed_at IS NULL""", hash,
            ) != 1) throw LoginConflict()
            val claimed = store.db.update(
                """INSERT INTO web_bff.activations(nonce_hash,activation_cipher,expires_at)
                   VALUES (?, ?, clock_timestamp()+interval '20 seconds')
                   ON CONFLICT(nonce_hash) DO UPDATE SET activation_cipher=excluded.activation_cipher,
                     expires_at=excluded.expires_at,confirm_uncertain=false
                   WHERE activations.expires_at<=clock_timestamp()""",
                hash, reservation.toByteArray(),
            )
            if (claimed == 0) throw LoginConflict()
        }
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
            """SELECT a.activation_cipher FROM web_bff.activations a
               JOIN web_bff.login_intents i ON i.nonce_hash=a.nonce_hash
               WHERE a.nonce_hash=? AND a.expires_at>clock_timestamp() AND octet_length(a.activation_cipher)>43
                 AND i.expires_at>clock_timestamp() AND i.claimed_at IS NULL""",
            { rs, _ -> rs.getBytes(1) }, hash,
        ).singleOrNull() ?: throw LoginConflict()
        val id = UUID.fromString(store.secrets.open(hash, "activation", cipher))
        try {
            owners.confirm(id, code)
        } catch (failure: SessionUnavailable) {
            // Identity may have committed. Keep the encrypted setup for a manual retry
            // but permit a separate login with fresh credentials in the same browser.
            store.db.update(
                "UPDATE web_bff.activations SET confirm_uncertain=true WHERE nonce_hash=? AND activation_cipher=?",
                hash, cipher,
            )
            throw failure
        }
        store.db.update("DELETE FROM web_bff.activations WHERE nonce_hash=? AND activation_cipher=?", hash, cipher)
    }
}
