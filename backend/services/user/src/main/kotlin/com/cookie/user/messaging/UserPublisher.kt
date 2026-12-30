package com.cookie.user.messaging

import com.cookie.platform.messaging.EventEnvelope
import com.cookie.platform.messaging.subject
import com.cookie.user.config.UserProperties
import com.cookie.user.persistence.JdbcUserStore
import io.micrometer.core.instrument.MeterRegistry
import io.nats.client.JetStreamOptions
import io.nats.client.impl.Headers
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ThreadLocalRandom

@Component
class UserPublisher(private val broker:UserBroker,private val store:JdbcUserStore,private val properties:UserProperties,registry:MeterRegistry) {
    private val failures=registry.counter("cookie.user.outbox.failures")
    private val recoveryFailures = registry.counter("cookie.user.outbox.recovery.failures")
    private val published=registry.counter("cookie.user.outbox.published")
    private data class Claimed(val id:UUID,val claim:UUID,val body:EventEnvelope,val attempts:Int)
    @Scheduled(fixedDelay=500)
    fun poll() {
        if(!properties.messagingEnabled) return
        val deadline=System.nanoTime()+Duration.ofSeconds(15).toNanos()
        repeat(20) {
            if(Thread.currentThread().isInterrupted || System.nanoTime()>deadline) return
            val claim=try { claim() } catch (_:Exception) { failures.increment();return } ?: return
            try {
                val stream=broker.connection().jetStream(JetStreamOptions.builder().requestTimeout(Duration.ofSeconds(10)).build())
                stream.publish(claim.body.subject(),Headers().add("Nats-Msg-Id",claim.id.toString()),store.mapper.writeValueAsBytes(claim.body))
                val recorded = store.jdbc.update("""UPDATE outbox_events SET published_at=now(),claim_id=NULL,claimed_until=NULL,last_error=NULL
                    WHERE event_id=? AND claim_id=? AND published_at IS NULL""",claim.id,claim.claim)
                if (recorded == 1) published.increment() else failures.increment()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (failure: Exception) {
                if (Thread.currentThread().isInterrupted || failure.cause is InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
                failures.increment()
                // Failed bookkeeping leaves a lease that expires; it cannot starve unrelated rows.
                try {
                    val cap=(1000L shl (claim.attempts-1).coerceIn(0,9)).coerceAtMost(300000)
                    val delay=if(cap==1000L) cap else ThreadLocalRandom.current().nextLong(cap/2,cap+1)
                    store.jdbc.update("""UPDATE outbox_events SET available_at=now()+(? * interval '1 millisecond'),
                        claim_id=NULL,claimed_until=NULL,last_error='publish_failed' WHERE event_id=? AND claim_id=? AND published_at IS NULL""",delay,claim.id,claim.claim)
                } catch (_: Exception) {
                    recoveryFailures.increment()
                }
            }
        }
    }
    private fun claim():Claimed? {
        val token=UUID.randomUUID()
        return store.jdbc.query("""WITH pending AS (
            SELECT event_id FROM outbox_events WHERE published_at IS NULL AND available_at<=now()
            AND (claimed_until IS NULL OR claimed_until<=now()) ORDER BY available_at,event_id FOR UPDATE SKIP LOCKED LIMIT 1)
            UPDATE outbox_events o SET claim_id=?,claimed_until=now()+interval '30 seconds',attempt_count=attempt_count+1
            FROM pending p WHERE o.event_id=p.event_id RETURNING o.*""",{ r,_ ->
                val id=r.getObject("event_id",UUID::class.java)
                val body = store.envelope(id, r.getObject("user_id", UUID::class.java), r.getString("event_type"),
                    r.getLong("aggregate_version"), r.getInt("event_version"), r.getTimestamp("occurred_at").toInstant(),
                    store.mapper.readTree(r.getString("payload")))
                Claimed(id, token, body, r.getInt("attempt_count"))
            },token).singleOrNull()
    }
}
