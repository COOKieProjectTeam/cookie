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
                     expires_at=excluded.expires_at,unresolved_confirmations=0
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
        // Commit before dispatch. Even process death after Identity commits must
        // allow a separate login. The setup itself never authenticates the owner.
        val (cipher, id) = checkNotNull(store.tx.execute {
            if (store.db.queryForList(
                """SELECT 1 FROM web_bff.login_intents WHERE nonce_hash=? AND expires_at>clock_timestamp()
                   AND claimed_at IS NULL FOR UPDATE""", hash,
            ).isEmpty()) throw LoginConflict()
            val encrypted = store.db.query(
                """UPDATE web_bff.activations SET unresolved_confirmations=unresolved_confirmations+1
                   WHERE nonce_hash=? AND expires_at>clock_timestamp() AND octet_length(activation_cipher)>43
                   RETURNING activation_cipher""",
                { rs, _ -> rs.getBytes(1) }, hash,
            ).singleOrNull() ?: throw LoginConflict()
            encrypted to UUID.fromString(store.secrets.open(hash, "activation", encrypted))
        })
        try {
            owners.confirm(id, code)
        } catch (failure: Exception) {
            if (failure is LoginDenied || (failure is ApiFailure && failure.status in 400..499)) store.db.update(
                """UPDATE web_bff.activations SET unresolved_confirmations=unresolved_confirmations-1
                   WHERE nonce_hash=? AND activation_cipher=?""", hash, cipher,
            )
            throw failure
        }
        store.db.update("DELETE FROM web_bff.activations WHERE nonce_hash=? AND activation_cipher=?", hash, cipher)
    }
}
