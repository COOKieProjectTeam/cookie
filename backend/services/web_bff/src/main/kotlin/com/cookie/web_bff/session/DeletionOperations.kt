package com.cookie.web_bff.session

import com.cookie.web_bff.generated.browser.model.*
import java.sql.Timestamp
import java.time.Duration
import java.util.UUID

/** Browser custody outlives account access. No cookie contains a service capability. */
internal class DeletionOperations(
    private val store: SessionStore,
    private val site: SiteIdentity,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private val db = store.db
    private val secrets = store.secrets

    private class Ticket(val id: UUID, val secret: String, val key: UUID?, val checkFirst: Boolean)

    private fun browserHash(cookie: String?) = cookie?.let(secrets::hash)
        ?: throw ApiFailure(403, "MISSING_BROWSER_RECEIPT")

    // Keep an unresolved capability for the marker's one-year lifetime plus
    // Identity's 30-day receipt window. Never extend a known completion.
    fun renew(cookie: String?) {
        db.update(
            """UPDATE web_bff.deletion_receipts SET expires_at = now() + interval '395 days'
               WHERE browser_hash=? AND (accepted OR uncertain) AND NOT completed AND expires_at>now()""",
            browserHash(cookie),
        )
    }

    private fun acquire(browser: String, session: AuthorizedSession, claim: UUID): Ticket = checkNotNull(store.tx.execute {
        val id = UUID.randomUUID()
        val key = UUID.randomUUID()
        // Serialize the per-browser quota across sessions on separate replicas.
        db.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 1))", { _, _ -> Unit }, browser)
        db.update("DELETE FROM web_bff.deletion_receipts WHERE browser_hash=? AND expires_at<=now()", browser)
        if (db.queryForObject(
                """SELECT count(*) >= 12 AND count(*) FILTER (WHERE account_id=?)=0
                   FROM web_bff.deletion_receipts WHERE browser_hash=?""",
                Boolean::class.javaObjectType, session.account, browser,
            ) == true
        ) throw ApiFailure(429, "RECEIPT_LIMIT", 60)
        db.update(
            """INSERT INTO web_bff.deletion_receipts
               (receipt_id, account_id, browser_hash, secret_cipher, retry_key_cipher)
               VALUES (?, ?, ?, ?, ?) ON CONFLICT (account_id, browser_hash) DO NOTHING""",
            id, session.account, browser, secrets.seal(id.toString(), "status", randomId()),
            secrets.seal(id.toString(), "delete", key.toString()),
        )
        val ticket = db.query(
            """SELECT receipt_id,secret_cipher,retry_key_cipher,uncertain,clock_timestamp(),
                      greatest(retry_at,lease_until)
               FROM web_bff.deletion_receipts WHERE account_id=? AND browser_hash=? FOR UPDATE""",
            { rs, _ ->
                val row = rs.getObject(1, UUID::class.java)
                val now = rs.getTimestamp(5).toInstant()
                val due = rs.getTimestamp(6)?.toInstant()
                if (due != null && due > now) throw ApiFailure(429, "RATE_LIMITED", Duration.between(now,due).seconds + 1)
                val storedKey = rs.getBytes(3) ?: throw LoginConflict()
                Ticket(row, secrets.open(row.toString(), "status", rs.getBytes(2)),
                    UUID.fromString(secrets.open(row.toString(), "delete", storedKey)), rs.getBoolean(4))
            }, session.account, browser,
        ).singleOrNull() ?: throw LoginConflict()
        db.update(
            """UPDATE web_bff.deletion_receipts SET claim_id=?, lease_until=now()+interval '15 seconds',
               uncertain=true, expires_at=now()+interval '395 days', missing_since=NULL WHERE receipt_id=?""",
            claim, ticket.id,
        )
        ticket
    })

    fun purgeExpiredLimits() {
        db.update("""DELETE FROM web_bff.receipt_limits WHERE ctid IN
            (SELECT ctid FROM web_bff.receipt_limits WHERE expires_at<=now()
             ORDER BY expires_at LIMIT 100 FOR UPDATE SKIP LOCKED)""")
    }

    // The UPDATE can wait on another replica. Read the shared limit in a new
    // READ COMMITTED statement afterwards. A blocked attempt rolls back its turn.
    private fun reserveLookup(ticket: Ticket, scope: String) = store.tx.execute {
        if (ticket.key == null && db.update(
                """UPDATE web_bff.deletion_receipts SET last_checked_at=clock_timestamp()
                   WHERE receipt_id=? AND expires_at>clock_timestamp()""", ticket.id,
            ) != 1
        ) return@execute false
        val wait = db.query(
            """SELECT greatest(1, ceil(extract(epoch FROM expires_at-clock_timestamp())))::bigint
               FROM web_bff.receipt_limits WHERE scope_hash=? AND expires_at>clock_timestamp()""",
            { rs, _ -> rs.getLong(1) }, scope,
        ).singleOrNull()
        if (wait != null) throw ApiFailure(429, "RATE_LIMITED", wait)
        true
    } == true

    // Both polling and the pre-replay lookup share Identity's per-address limit.
    private fun lookup(ticket: Ticket): BrowserDeletionReceipt? {
        val address = site.address()
        val scope = secrets.receiptScope(address)
        if (!reserveLookup(ticket, scope)) return null
        val receipt = try {
            site.read<BrowserDeletionReceipt>(
                site.call("account-deletion-status", mapOf("statusSecret" to ticket.secret), clientIp = address),
            )
        } catch (failure: ApiFailure) {
            if (failure.status == 429) {
                val delay = db.queryForObject(
                    """INSERT INTO web_bff.receipt_limits AS prior(scope_hash,expires_at)
                       VALUES (?,clock_timestamp()+?*interval '1 second')
                       ON CONFLICT(scope_hash) DO UPDATE SET expires_at=greatest(prior.expires_at,excluded.expires_at)
                       RETURNING greatest(1,ceil(extract(epoch FROM expires_at-clock_timestamp())))::bigint""",
                    Long::class.java, scope, failure.delay ?: 1L,
                )
                throw ApiFailure(429, "RATE_LIMITED", delay)
            }
            if (failure.status == 404) {
                // A single miss is inconclusive. Require a second confirmed miss
                // at least one full receipt window later with no intervening hit.
                // Never retire a command in flight or an idempotent retry.
                if (ticket.key == null) db.update(
                    """UPDATE web_bff.deletion_receipts
                       SET missing_since=coalesce(missing_since,now()),
                           expires_at=CASE WHEN missing_since <= now()-interval '30 days' THEN now() ELSE expires_at END
                       WHERE receipt_id=? AND NOT completed AND expires_at>now()
                         AND (lease_until IS NULL OR lease_until<=now()) AND (retry_at IS NULL OR retry_at<=now())""",
                    ticket.id,
                )
                return null
            }
            throw failure
        }
        if (receipt.status !in setOf("DELETION_PENDING", "DELETED") ||
            (receipt.status == "DELETED") != (receipt.completedAt != null)
        ) throw SessionUnavailable()
        val expires = receipt.completedAt?.toInstant()?.plus(Duration.ofDays(30))?.let(Timestamp::from)
        db.update(
            """UPDATE web_bff.deletion_receipts SET accepted=true, uncertain=false, account_id=NULL,
               retry_key_cipher=NULL, missing_since=NULL, completed=?, expires_at=coalesce(?, now()+interval '395 days')
               WHERE receipt_id=? AND NOT completed""", expires != null, expires, ticket.id,
        )
        return receipt
    }

    fun request(cookie: String?, session: AuthorizedSession, input: BrowserAccountDeletionRequest): BrowserDeletionAccepted {
        val claim = UUID.randomUUID()
        val ticket = acquire(browserHash(cookie), session, claim)
        val accepted = try {
            if (ticket.checkFirst && lookup(ticket) != null) {
                db.update("DELETE FROM web_bff.sessions WHERE account_id=?", session.account)
                throw LoginConflict()
            }
            val body = mutableMapOf("currentPassword" to input.currentPassword, "statusSecret" to ticket.secret)
            input.secondFactor?.let { body["secondFactor"] = it }
            val response = site.call("account-deletion-requests", body, session, 202, ticket.key)
            // A malformed acceptance cannot establish that the capability is unusable.
            if (!response.path("statusAvailable").isBoolean) throw SessionUnavailable()
            site.read<BrowserDeletionAccepted>(response).also {
                if (it.status != "DELETION_PENDING") throw SessionUnavailable()
            }
        } catch (failure: ApiFailure) {
            if (failure.status == 429 || ticket.checkFirst) {
                postpone(ticket, claim, failure.delay ?: 1, ticket.checkFirst)
            } else {
                db.update("DELETE FROM web_bff.deletion_receipts WHERE receipt_id=? AND claim_id=? AND account_id IS NOT NULL",
                    ticket.id, claim)
            }
            throw failure
        } catch (failure: SessionUnavailable) {
            postpone(ticket, claim, failure.retryAfterSeconds, true)
            throw failure
        }
        store.tx.executeWithoutResult {
            db.update("DELETE FROM web_bff.sessions WHERE account_id=?", session.account)
            if (accepted.statusAvailable) {
                db.update(
                    """UPDATE web_bff.deletion_receipts SET accepted=true, uncertain=false,
                       account_id=NULL, retry_key_cipher=NULL, lease_until=NULL, claim_id=NULL, missing_since=NULL
                       WHERE receipt_id=? AND claim_id=?""", ticket.id, claim,
                )
            } else {
                db.update("DELETE FROM web_bff.deletion_receipts WHERE receipt_id=? AND claim_id=? AND NOT accepted",
                    ticket.id, claim)
            }
        }
        return accepted
    }

    private fun postpone(ticket: Ticket, claim: UUID, seconds: Long, uncertain: Boolean) {
        db.update(
            """UPDATE web_bff.deletion_receipts SET lease_until=NULL,claim_id=NULL,
               retry_at=now()+?*interval '1 second', uncertain=?,
               expires_at=greatest(now()+?*interval '1 second'+interval '30 days',
                   CASE WHEN ? THEN now()+interval '395 days' ELSE now()+interval '30 days' END)
               WHERE receipt_id=? AND claim_id=? AND NOT accepted""",
            seconds, uncertain, seconds, uncertain, ticket.id, claim,
        )
    }

    fun status(cookie: String?, onLimited: (Long) -> Unit = {}): BrowserDeletionStatus {
        renew(cookie)
        val tickets = db.query(
            """SELECT receipt_id,secret_cipher FROM web_bff.deletion_receipts
               WHERE browser_hash=? AND (accepted OR uncertain) AND expires_at>now()
               ORDER BY last_checked_at NULLS FIRST, created_at, receipt_id LIMIT 12""",
            { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getBytes(2) }, browserHash(cookie),
        )
        val receipts = mutableListOf<BrowserDeletionReceipt>()
        var observed = false
        var retryAfter = 0L
        val start = nanoTime()
        for ((id, encrypted) in tickets) {
            if (nanoTime() - start >= Duration.ofSeconds(6).toNanos()) break
            try {
                val receipt = lookup(Ticket(id, secrets.open(id.toString(), "status", encrypted), null, false))
                observed = true // Includes an authoritative but inconclusive Identity 404.
                if (receipt != null) receipts.add(receipt)
            } catch (failure: SessionUnavailable) {
                retryAfter = maxOf(retryAfter, failure.retryAfterSeconds)
            } catch (failure: ApiFailure) {
                if (failure.status == 429) {
                    if (!observed) throw failure
                    onLimited(failure.delay ?: 1L)
                    break
                }
                retryAfter = maxOf(retryAfter, failure.delay ?: 1L)
            }
        }
        if (!observed && retryAfter > 0) {
            throw SessionUnavailable(retryAfter)
        }
        return BrowserDeletionStatus(receipts, receipts.size != tickets.size)
    }
}
