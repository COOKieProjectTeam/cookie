package com.cookie.web_bff.messaging

import com.cookie.platform.messaging.DevelopmentJetStreamTopology
import com.cookie.platform.messaging.JetStreamPullConsumer
import com.cookie.platform.messaging.NatsConnectionLifecycle
import com.cookie.platform.messaging.NatsConnectionSettings
import com.cookie.web_bff.session.StoreBinding
import io.micrometer.core.instrument.MeterRegistry
import io.nats.client.api.AckPolicy
import io.nats.client.api.DeliverPolicy
import jakarta.annotation.PreDestroy
import org.springframework.context.annotation.Condition
import org.springframework.context.annotation.ConditionContext
import org.springframework.context.annotation.Conditional
import org.springframework.core.env.Environment
import org.springframework.core.type.AnnotatedTypeMetadata
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.time.Duration
import javax.sql.DataSource

internal class LiveSite : Condition {
    override fun matches(context: ConditionContext, metadata: AnnotatedTypeMetadata) =
        context.environment.getProperty("web-bff.realm") == "site" &&
            !context.environment.getProperty("web-bff.identity-origin").isNullOrBlank()
}

@Component
@Conditional(LiveSite::class)
class SiteDeletionConsumer(
    env: Environment,
    source: DataSource,
    binding: StoreBinding,
    mapper: ObjectMapper,
    metrics: MeterRegistry,
) {
    private val local = env.activeProfiles.isNotEmpty() && env.activeProfiles.all { it == "test" || it == "dev" }
    private val provision = env.getProperty("web-bff.nats-provision-local", Boolean::class.java, false)
    private val url = env.getProperty("web-bff.nats-url", "")
    private val settings = NatsConnectionSettings(
        url, local, env.getProperty("COOKIE_NATS_CREDENTIALS_PATH", ""),
        env.getProperty("COOKIE_NATS_TRUSTSTORE_PATH", ""), env.getProperty("COOKIE_NATS_TRUSTSTORE_PASSWORD", ""),
    )
    private val deletion = SiteDeletion(source, binding, mapper)
    private val broker = NatsConnectionLifecycle(
        options = { settings.options("cookie-web-bff-site", "_INBOX.cookie.web_bff") },
        initialize = {
            if (provision) DevelopmentJetStreamTopology.ensure(
                it, SiteDeletion.STREAM, SiteDeletion.DURABLE, listOf(SiteDeletion.SUBJECT),
            )
        },
    )

    init {
        require(local || !provision) { "Web BFF broker provisioning is local only" }
        require(url.isNotBlank()) { "The live Web BFF site must receive deletion events" }
        settings.validate()
    }

    private val runner = JetStreamPullConsumer(
        connection = {
            val connection = broker.connection()
            val config = connection.jetStreamManagement()
                .getConsumerInfo(SiteDeletion.STREAM, SiteDeletion.DURABLE).consumerConfiguration
            check(config.ackPolicy == AckPolicy.Explicit && config.deliverPolicy == DeliverPolicy.All &&
                config.deliverSubject == null && config.filterSubjects == listOf(SiteDeletion.SUBJECT) &&
                config.ackWait == Duration.ofSeconds(60) && config.maxDeliver == -1L && config.maxAckPending == 100L)
            connection
        },
        stream = SiteDeletion.STREAM,
        durable = SiteDeletion.DURABLE,
        handle = { if (!deletion.handle(it.subject, it.data)) metrics.counter("cookie.web_bff.deletion.duplicates").increment() },
        invalidReason = { if (it is InvalidSiteDeletion) "invalid_deletion_envelope" else null },
        quarantine = { message, _ -> deletion.quarantine(message.metaData().streamSequence(), message.data) },
        processed = { metrics.counter("cookie.web_bff.deletion.processed").increment() },
        quarantined = { metrics.counter("cookie.web_bff.deletion.quarantined").increment() },
        failed = { metrics.counter("cookie.web_bff.deletion.failed").increment() },
        recoveryFailed = { metrics.counter("cookie.web_bff.deletion.recovery.failed").increment() },
    )

    @Scheduled(fixedDelay = 200)
    fun poll() = runner.poll()

    @PreDestroy
    fun close() = broker.close()
}
