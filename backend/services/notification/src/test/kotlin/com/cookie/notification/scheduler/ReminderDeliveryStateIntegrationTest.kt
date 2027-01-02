package com.cookie.notification.scheduler

import com.cookie.notification.config.DeliveryProperties
import com.cookie.notification.delivery.DeliveryMetrics
import com.cookie.notification.delivery.DeliveryWorker
import com.cookie.notification.delivery.FcmPushSender
import com.cookie.notification.delivery.JdbcDeliveryRepository
import com.cookie.notification.delivery.VerificationSender
import com.cookie.notification.domain.DevicePlatform
import com.cookie.notification.domain.RegisterDevice
import com.cookie.notification.domain.ReminderKind
import com.cookie.notification.domain.SettingsPatch
import com.cookie.notification.messaging.NotificationEventHandler
import com.cookie.notification.persistence.JdbcNotificationRepository
import com.cookie.notification.persistence.updateSettings
import com.cookie.notification.security.VerificationPayloadDecryptor
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.spy
import org.mockito.Mockito.verifyNoInteractions
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.json.JsonMapper
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

@Tag("integration")
@Testcontainers
class ReminderDeliveryStateIntegrationTest {
    private lateinit var jdbc: JdbcTemplate
    private lateinit var repository: JdbcNotificationRepository
    private lateinit var deliveries: JdbcDeliveryRepository
    private lateinit var scheduler: ReminderScheduler
    private lateinit var events: NotificationEventHandler
    private lateinit var eligibility: ProjectedPushEligibility
    private lateinit var transactions: TransactionTemplate
    private val clock = AtomicReference(Instant.now().truncatedTo(ChronoUnit.MICROS))
    private val registry = SimpleMeterRegistry()
    private val mapper = JsonMapper.builder().findAndAddModules().build()

    @BeforeEach
    fun setup() {
        val source = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
        Flyway.configure().dataSource(source).load().migrate()
        jdbc = JdbcTemplate(source)
        jdbc.execute("""TRUNCATE delivery_attempts,delivery_jobs,settings_commands,settings,push_devices,inbox_events,
            event_projections,reminder_deadlines,reminder_occurrences,account_tombstones,message_quarantine""")
        val manager = DataSourceTransactionManager(source)
        val tx = TransactionTemplate(manager)
        transactions = tx
        repository = spy(JdbcNotificationRepository(jdbc, tx))
        doAnswer { clock.get() }.`when`(repository).now()
        deliveries = JdbcDeliveryRepository(jdbc, manager)
        val index = RedisDeadlineIndex(mock(StringRedisTemplate::class.java), jdbc, registry)
        scheduler = ReminderScheduler(jdbc, repository, tx, deliveries, index, mapper, registry, true)
        events = NotificationEventHandler(jdbc, tx, repository, deliveries, mapper)
        eligibility = ProjectedPushEligibility(jdbc, repository, tx, mapper)
    }

    @AfterEach
    fun close() { registry.close() }

    @ParameterizedTest
    @ValueSource(strings = ["start", "end", "timezone", "timezone-after-expiry"])
    fun `quiet schedule changes wake deferred pushes without bypassing provider backoff`(change: String) {
        clock.set(nextDay(Instant.now()).plusSeconds(22 * 3600 + 58 * 60))
        val user = dailyUser(ReminderKind.WEIGH)
        repository.registerDevice(user, RegisterDevice(DevicePlatform.ANDROID, "second", "second-$user"))
        repository.updateSettings(user, SettingsPatch(quietStart = LocalTime.of(23, 0), quietEnd = LocalTime.of(8, 0)))
        scheduler.process(user)
        val (quiet, throttled) = deliveries.claim(2)
        clock.set(clock.get().plusSeconds(4 * 60))
        val oldEnd = nextDay(clock.get()).plusSeconds(8 * 3600)
        deliveries.retry(quiet, "QUIET_HOURS", Duration.between(Instant.now(), oldEnd))
        if (change == "timezone-after-expiry") {
            // Only a fully unsent occurrence can reopen after expiry.
            deliveries.retry(throttled, "CHANNEL_PAUSED", Duration.ofMinutes(1))
        } else {
            deliveries.withPushSubmission(throttled) {
                deliveries.markPushSubmission(throttled)
                deliveries.retry(throttled, "FCM_RATE_LIMIT", Duration.ofMinutes(10), providerFailure = true)
            }
        }
        fun retryAt(id: UUID) = jdbc.queryForObject("SELECT next_attempt_at FROM delivery_jobs WHERE id=?",
            Timestamp::class.java, id)!!.toInstant()
        val backoff = retryAt(throttled.id)
        assertThat(retryAt(quiet.id)).isAfter(quiet.expiresAt)
        repository.updateSettings(user, SettingsPatch(locale = "en"))
        assertThat(deliveries.claim(2)).isEmpty()

        if (change == "timezone-after-expiry") {
            // The old timezone crossed midnight before the user travelled west.
            clock.set(nextDay(clock.get()).plusSeconds(1800))
            jdbc.update("UPDATE delivery_jobs SET expires_at=now()-interval '1 second' WHERE id=?", quiet.id)
            deliveries.maintain()
            assertThat(jdbc.queryForObject("SELECT status FROM delivery_jobs WHERE id=?", String::class.java, quiet.id))
                .isEqualTo("EXPIRED")
        }
        repository.updateSettings(user, when (change) {
            "start" -> SettingsPatch(quietStart = LocalTime.of(8, 0))
            "end" -> SettingsPatch(quietEnd = LocalTime.of(23, 0))
            else -> SettingsPatch(timezone = "America/New_York")
        })
        scheduler.process(user)
        val resumed = deliveries.claim(2).single()
        assertThat(resumed.id).isEqualTo(quiet.id)
        assertThat(resumed.providerFailureCount).isZero()
        assertThat(eligibility.isEligible(user, resumed.kind, requireNotNull(resumed.occurrenceId), clock.get())).isTrue()
        assertThat(retryAt(throttled.id)).isEqualTo(backoff)
        assertThat(jdbc.queryForObject("SELECT count(*) FROM delivery_jobs", Long::class.java)).isEqualTo(2)
    }

    @Test
    fun `full Redis and PostgreSQL batches both progress and PostgreSQL wins over stale hints`() {
        val dbOnly = user(food = true, water = false)
        val staleHint = user(food = true, water = false)
        val redisOnly = user(food = true, water = false)
        val now = clock.get()
        // Two oldest accounts followed by 98 orphaned deadlines fill the PostgreSQL sweep.
        // The last account is due, but only Redis can pick it up on this tick.
        jdbc.update("UPDATE reminder_deadlines SET due_at=? WHERE user_id IN (?,?)",
            Timestamp.from(now.minusSeconds(120)), dbOnly, staleHint)
        jdbc.update("""INSERT INTO reminder_deadlines(user_id,due_at)
            SELECT gen_random_uuid(),? FROM generate_series(1,98)""", Timestamp.from(now.minusSeconds(60)))
        val hints = jdbc.query("SELECT user_id,generation FROM reminder_deadlines WHERE user_id<>? ORDER BY due_at",
            { row, _ ->
                val id = row.getObject(1, UUID::class.java)
                DeadlineHint(id, row.getLong(2) - if (id == staleHint) 1L else 0L)
            }, dbOnly)
        assertThat(hints).hasSize(100)
        val redis = mock(RedisDeadlineIndex::class.java)
        doAnswer { hints }.`when`(redis).due(now, 100)
        ReminderScheduler(jdbc, repository, transactions, deliveries, redis, mapper, registry, true).tick()

        assertThat(jdbc.queryForList("SELECT user_id FROM delivery_jobs", UUID::class.java))
            .containsExactlyInAnyOrder(dbOnly, staleHint, redisOnly)
    }

    @ParameterizedTest
    @ValueSource(ints = [15, 14]) // The preceding open day may be the 14th after a skipped date.
    fun `backdated meals keep FOOD anchored to the latest actual meal`(previousDay: Int) {
        val today = clock.get().atZone(ZoneOffset.UTC).toLocalDate().plusMonths(1).withDayOfMonth(16)
        fun at(day: LocalDate, hour: Int) = day.atTime(hour, 0).toInstant(ZoneOffset.UTC)
        val previous = today.withDayOfMonth(previousDay)
        clock.set(at(today, 14))
        val user = user(food = true, water = false)
        val lunch = UUID.randomUUID()
        val other = UUID.randomUUID()
        fun expectDeadline(hour: Int) {
            scheduler.process(user)
            assertThat(jdbc.queryForObject("SELECT due_at FROM reminder_deadlines", Timestamp::class.java)!!.toInstant())
                .isEqualTo(at(today, hour))
            assertThat(jdbc.queryForObject("SELECT count(*) FROM delivery_jobs", Long::class.java)).isZero()
        }

        meal(user, lunch, at(today, 13), 1)
        expectDeadline(17)
        clock.set(at(today, 15))
        meal(user, other, at(previous, 19), 1)
        expectDeadline(17)
        clock.set(at(today, 16))
        meal(user, other, at(today, 15), 2)
        expectDeadline(19)
        meal(user, other, at(previous, 20), 3)
        expectDeadline(17)
        meal(user, other, at(today, 15), 2) // Delayed replay of the move into today.
        expectDeadline(17)

        clock.set(at(today, 17))
        scheduler.process(user)
        val job = deliveries.claim(2).single()
        assertThat(job.kind).isEqualTo("FOOD")
        val id = requireNotNull(job.occurrenceId)
        assertThat(jdbc.queryForObject("SELECT cycle_key FROM reminder_occurrences WHERE id=?", String::class.java, id))
            .endsWith(":$lunch")
        assertThat(eligibility.isEligible(user, job.kind, id, clock.get())).isTrue()
    }

    @ParameterizedTest
    @ValueSource(ints = [15, 14])
    fun `a previous day overage cannot trigger or sustain today's calorie warning`(previousDay: Int) {
        val today = clock.get().atZone(ZoneOffset.UTC).toLocalDate().plusMonths(1).withDayOfMonth(16)
        val previous = today.withDayOfMonth(previousDay)
        clock.set(today.atTime(14, 0).toInstant(ZoneOffset.UTC))
        val kind = ReminderKind.CALORIES_EXCEEDED
        val user = dailyUser(kind)
        dailyCondition(user, kind, eligible = true, version = 5, date = previous)
        scheduler.process(user)
        assertThat(jdbc.queryForObject("SELECT version FROM event_projections WHERE kind='PROGRESS' AND entity_id=?",
            Long::class.java, "UTC:$previous")).isEqualTo(5)
        assertThat(jdbc.queryForObject("SELECT count(*) FROM delivery_jobs", Long::class.java)).isZero()

        dailyCondition(user, kind, eligible = true, version = 1)
        scheduler.process(user)
        val job = deliveries.claim(2).single()
        assertThat(job.kind).isEqualTo(kind.name)
        val id = requireNotNull(job.occurrenceId)
        assertThat(eligibility.isEligible(user, job.kind, id, clock.get())).isTrue()

        dailyCondition(user, kind, eligible = false, version = 2)
        dailyCondition(user, kind, eligible = true, version = 6, date = previous)
        dailyCondition(user, kind, eligible = true, version = 1)
        assertThat(eligibility.isEligible(user, job.kind, id, clock.get())).isFalse()
        scheduler.process(user)
        assertThat(deliveries.claim(1)).isEmpty()
    }

    @Test
    fun `deleting the latest meal restores the previous FOOD timer and cancels stale pushes despite replay`() {
        val day = nextDay(clock.get())
        fun at(hour: Long) = day.plusSeconds(hour * 3600)
        clock.set(at(17))
        val user = user(food = true, water = false) // Active since 09:00 UTC, four hours of inactivity.
        val settings = repository.settings(user)
        val lunch = UUID.randomUUID()
        val dinner = UUID.randomUUID()
        meal(user, lunch, at(13), 1)
        meal(user, dinner, at(17), 1)
        scheduler.process(user)
        assertThat(jdbc.queryForObject("SELECT due_at FROM reminder_deadlines", Timestamp::class.java)!!.toInstant())
            .isEqualTo(at(21))

        clock.set(at(21))
        fun claimFood(cycle: String, scheduled: Instant) = deliveries.claim(2).single().also { job ->
            assertThat(job.kind).isEqualTo("FOOD")
            val id = requireNotNull(job.occurrenceId)
            assertThat(jdbc.queryForObject("SELECT cycle_key FROM reminder_occurrences WHERE id=?", String::class.java, id))
                .isEqualTo("${at(9)}:$cycle")
            val scheduledAt = jdbc.queryForObject("SELECT scheduled_at FROM reminder_occurrences WHERE id=?",
                Timestamp::class.java, id)!!.toInstant()
            assertThat(scheduledAt).isEqualTo(scheduled)
            assertThat(eligibility.isEligible(user, job.kind, id, clock.get())).isTrue()
        }

        scheduler.process(user)
        val stale = claimFood(dinner.toString(), at(21))
        val deletion = UUID.randomUUID()
        meal(user, dinner, null, 3, deletion)
        scheduler.process(user)
        val restored = claimFood(lunch.toString(), at(17))
        meal(user, dinner, null, 3, deletion) // Broker redelivery.
        meal(user, dinner, null, 3) // Same version in a distinct envelope.
        meal(user, dinner, at(17), 2) // Delayed update must not resurrect dinner.
        scheduler.process(user)
        assertThat(deliveries.claim(1)).isEmpty()
        assertThat(eligibility.isEligible(user, restored.kind, requireNotNull(restored.occurrenceId), clock.get())).isTrue()

        val fcm = mock(FcmPushSender::class.java)
        val worker = DeliveryWorker(deliveries, mock(VerificationPayloadDecryptor::class.java),
            mock(VerificationSender::class.java), fcm, eligibility, Clock.fixed(clock.get(), ZoneOffset.UTC),
            DeliveryProperties(), DeliveryMetrics(jdbc, registry))
        try {
            worker.process(stale)
            meal(user, lunch, null, 2)
            scheduler.process(user)
            claimFood("initial", at(13)) // No meals left, so count from activation at 09:00.
            worker.process(restored)
            verifyNoInteractions(fcm)
            for (job in listOf(stale, restored)) {
                assertThat(jdbc.queryForObject("SELECT status FROM delivery_jobs WHERE id=?", String::class.java, job.id))
                    .isEqualTo("CANCELLED")
            }
            scheduler.process(user)
            assertThat(deliveries.claim(1)).isEmpty()
            assertThat(repository.settings(user)).isEqualTo(settings)
        } finally {
            worker.close()
        }
    }

    @Test
    fun `corrected meal rearms an entirely unsent FOOD occurrence at its new deadline only`() {
        val originalNow = clock.get()
        val user = user(food = true, water = false)
        val meal = UUID.randomUUID()
        meal(user, meal, originalNow.minusSeconds(14_400), 1)
        scheduler.process(user)
        val occurrence = jdbc.queryForObject("SELECT id FROM reminder_occurrences WHERE kind='FOOD'", UUID::class.java)!!
        val first = deliveries.claim(1).single()

        meal(user, meal, originalNow.minusSeconds(3_600), 2)
        assertThat(eligibility.isEligible(user, "FOOD", occurrence, originalNow)).isFalse()
        deliveries.finish(first, "CANCELLED", "NO_LONGER_ELIGIBLE")
        clock.set(Instant.now().truncatedTo(ChronoUnit.MICROS).plusSeconds(1))
        scheduler.process(user)
        assertThat(status()).isEqualTo("CANCELLED")
        assertThat(jdbc.queryForObject("SELECT due_at FROM reminder_deadlines WHERE user_id=?", Timestamp::class.java, user)!!.toInstant())
            .isEqualTo(minOf(originalNow.plusSeconds(10_800), nextDay(clock.get())))

        clock.set(originalNow.plusSeconds(10_800))
        scheduler.process(user)
        assertThat(status()).isEqualTo("PENDING")
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reminder_occurrences", Long::class.java)).isEqualTo(1)
        assertThat(jdbc.queryForObject("SELECT count(*) FROM delivery_jobs", Long::class.java)).isEqualTo(1)
        assertThat(jdbc.queryForObject("SELECT occurrence_id FROM delivery_jobs", UUID::class.java)).isEqualTo(occurrence)
        assertThat(eligibility.isEligible(user, "FOOD", occurrence, clock.get())).isTrue()

        // Once submitted, another edit and delivery metadata retention cannot consume the cycle twice.
        val resumed = deliveries.claim(1).single()
        deliveries.withPushSubmission(resumed) {
            deliveries.markPushSubmission(resumed)
            deliveries.finish(resumed, "ACCEPTED", "PROVIDER_ACCEPTED")
        }
        meal(user, meal, originalNow.minusSeconds(7_200), 3)
        scheduler.process(user)
        assertThat(status()).isEqualTo("ACCEPTED")
        jdbc.update("DELETE FROM delivery_jobs")
        transactions.executeWithoutResult { repository.dirty(user, clock.get()) }
        scheduler.process(user)
        assertThat(jdbc.queryForObject("SELECT count(*) FROM delivery_jobs", Long::class.java)).isZero()
        assertThat(jdbc.queryForObject("SELECT last_submitted_at IS NOT NULL FROM reminder_occurrences", Boolean::class.java)).isTrue()
    }

    @Test
    fun `delayed water submission advances scheduler two hours from actual dispatch`() {
        val current = Instant.now().truncatedTo(ChronoUnit.MICROS)
        clock.set(current.minusSeconds(7_140))
        val user = user(food = false, water = true)
        scheduler.process(user)
        val job = deliveries.claim(1).single()
        val reservation = jdbc.queryForObject("SELECT last_water_reminder_at FROM settings WHERE user_id=?", Timestamp::class.java, user)!!.toInstant()
        assertThat(reservation).isEqualTo(clock.get())

        clock.set(current)
        deliveries.withPushSubmission(job) {
            deliveries.markPushSubmission(job)
            deliveries.finish(job, "ACCEPTED", "PROVIDER_ACCEPTED")
        }
        val submission = jdbc.queryForObject("SELECT last_water_submission_at FROM settings WHERE user_id=?", Timestamp::class.java, user)!!.toInstant()
        assertThat(submission).isAfter(reservation.plusSeconds(7_000))
        assertThat(jdbc.queryForObject("SELECT last_water_submission_occurrence_id FROM settings WHERE user_id=?", UUID::class.java, user))
            .isEqualTo(job.occurrenceId)
        // The mark dirties the durable deadline even if the enqueue-based wakeup was already in the past.
        clock.set(submission.plusSeconds(60))
        scheduler.process(user)
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reminder_occurrences WHERE kind='WATER'", Long::class.java)).isEqualTo(1)
        assertThat(jdbc.queryForObject("SELECT due_at FROM reminder_deadlines WHERE user_id=?", Timestamp::class.java, user)!!.toInstant())
            .isEqualTo(minOf(submission.plusSeconds(7_200), nextDay(clock.get())))
    }

    @ParameterizedTest
    @EnumSource(ReminderKind::class, names = ["WEIGH", "CALORIES_EXCEEDED", "CALORIES_UNDER_TARGET"])
    fun `corrected daily projection rearms the same entirely unsent occurrence and jobs`(kind: ReminderKind) {
        clock.set(nextDay(Instant.now()).plusSeconds(21 * 3_600))
        val user = dailyUser(kind)
        dailyCondition(user, kind, eligible = true, version = 1)
        scheduler.process(user)
        val first = deliveries.claim(1).single()
        val occurrence = requireNotNull(first.occurrenceId)

        dailyCondition(user, kind, eligible = false, version = 2)
        assertThat(eligibility.isEligible(user, kind.name, occurrence, clock.get())).isFalse()
        deliveries.finish(first, "CANCELLED", "NO_LONGER_ELIGIBLE")
        scheduler.process(user)
        assertThat(status()).isEqualTo("CANCELLED")

        dailyCondition(user, kind, eligible = true, version = 3)
        scheduler.process(user)
        assertThat(status()).isEqualTo("PENDING")
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reminder_occurrences", Long::class.java)).isEqualTo(1)
        assertThat(jdbc.queryForObject("SELECT count(*) FROM delivery_jobs", Long::class.java)).isEqualTo(1)
        assertThat(jdbc.queryForObject("SELECT id FROM delivery_jobs", UUID::class.java)).isEqualTo(first.id)
        assertThat(jdbc.queryForObject("SELECT occurrence_id FROM delivery_jobs", UUID::class.java)).isEqualTo(occurrence)
        assertThat(jdbc.queryForObject("SELECT expires_at FROM delivery_jobs", Timestamp::class.java)!!.toInstant())
            .isEqualTo(nextDay(clock.get()))
        assertThat(eligibility.isEligible(user, kind.name, occurrence, clock.get())).isTrue()

        val resumed = deliveries.claim(1).single()
        deliveries.withPushSubmission(resumed) {
            deliveries.markPushSubmission(resumed)
            deliveries.finish(resumed, "ACCEPTED", "PROVIDER_ACCEPTED")
        }
        dailyCondition(user, kind, eligible = false, version = 4)
        dailyCondition(user, kind, eligible = true, version = 5)
        scheduler.process(user)
        assertThat(status()).isEqualTo("ACCEPTED")

        // Submission evidence, not retained job rows, consumes this daily cycle.
        jdbc.update("DELETE FROM delivery_jobs")
        transactions.executeWithoutResult { repository.dirty(user, clock.get()) }
        scheduler.process(user)
        assertThat(jdbc.queryForObject("SELECT count(*) FROM delivery_jobs", Long::class.java)).isZero()
        assertThat(jdbc.queryForObject("SELECT last_submitted_at IS NOT NULL FROM reminder_occurrences", Boolean::class.java)).isTrue()
    }

    @ParameterizedTest
    @EnumSource(ReminderKind::class, names = ["WEIGH", "CALORIES_EXCEEDED", "CALORIES_UNDER_TARGET"])
    fun `cancelled daily occurrence never resumes on the next local date`(kind: ReminderKind) {
        clock.set(nextDay(Instant.now()).plusSeconds(21 * 3_600))
        val user = dailyUser(kind)
        dailyCondition(user, kind, eligible = true, version = 1)
        scheduler.process(user)
        val first = deliveries.claim(1).single()
        val occurrence = requireNotNull(first.occurrenceId)
        val originalDate = clock.get().atZone(ZoneOffset.UTC).toLocalDate().toString()

        dailyCondition(user, kind, eligible = false, version = 2)
        deliveries.finish(first, "CANCELLED", "NO_LONGER_ELIGIBLE")
        clock.set(clock.get().plusSeconds(86_400))
        dailyCondition(user, kind, eligible = true, version = 3)
        scheduler.process(user)

        assertThat(eligibility.isEligible(user, kind.name, occurrence, clock.get())).isFalse()
        assertThat(jdbc.queryForObject("SELECT status FROM delivery_jobs WHERE id=?", String::class.java, first.id))
            .isEqualTo("CANCELLED")
        assertThat(jdbc.queryForObject("SELECT cycle_key FROM reminder_occurrences WHERE id=?", String::class.java, occurrence))
            .isEqualTo(originalDate)
        val next = deliveries.claim(1).single()
        assertThat(next.id).isNotEqualTo(first.id)
        assertThat(next.occurrenceId).isNotEqualTo(occurrence)
        assertThat(jdbc.queryForObject("SELECT cycle_key FROM reminder_occurrences WHERE id=?", String::class.java, next.occurrenceId))
            .isEqualTo(clock.get().atZone(ZoneOffset.UTC).toLocalDate().toString())
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reminder_occurrences", Long::class.java)).isEqualTo(2)
    }

    @ParameterizedTest
    @EnumSource(ReminderKind::class, names = ["WEIGH", "CALORIES_EXCEEDED", "CALORIES_UNDER_TARGET"])
    fun `daily rearms only cancellations and never another terminal result or submitted fanout`(kind: ReminderKind) {
        clock.set(nextDay(Instant.now()).plusSeconds(21 * 3_600))
        val user = dailyUser(kind)
        dailyCondition(user, kind, eligible = true, version = 1)
        scheduler.process(user)
        val first = deliveries.claim(1).single()
        deliveries.finish(first, "FAILED", "PERMANENT_FAILURE")

        // Even without a submission marker, other terminal results must not regain a retry budget.
        listOf("FAILED", "UNKNOWN", "ACCEPTED", "EXPIRED").forEach { terminal ->
            jdbc.update("UPDATE delivery_jobs SET status=? WHERE id=?", terminal, first.id)
            transactions.executeWithoutResult { repository.dirty(user, clock.get()) }
            scheduler.process(user)
            assertThat(status()).isEqualTo(terminal)
            assertThat(jdbc.queryForObject("SELECT count(*) FROM delivery_jobs", Long::class.java)).isEqualTo(1)
        }

        // One submitted target consumes the occurrence even if all remaining device jobs cancel.
        jdbc.update("UPDATE reminder_occurrences SET last_submitted_at=clock_timestamp() WHERE id=?", first.occurrenceId)
        jdbc.update("UPDATE delivery_jobs SET status='CANCELLED' WHERE id=?", first.id)
        transactions.executeWithoutResult { repository.dirty(user, clock.get()) }
        scheduler.process(user)
        assertThat(status()).isEqualTo("CANCELLED")
    }

    @ParameterizedTest
    @ValueSource(strings = ["FIRST_PLAN_READY", "NEXT_PLAN_READY", "PLAN_GENERATION_FAILED"])
    fun plannerIntentIsVersionedAndRecheckedBeforeDelivery(kind: String) {
        val user = user(false,false)
        val now = clock.get()
        val intent = UUID.randomUUID()
        val type = "meal.plan.notification.changed"
        fun change(revision: Long,active: Boolean,ttl:Long=600) {
            val payload = mapOf("userId" to user,"intentId" to intent,"kind" to kind,
                "cycleKey" to "cycle-1","notBefore" to now.minusSeconds(1).toString(),
                "expiresAt" to now.plusSeconds(ttl).toString(),"active" to active)
            val snapshot = mapper.writeValueAsBytes(mapOf("event_id" to UUID.randomUUID(),"event_type" to type,
                "event_version" to 1,"producer" to "meal_planner","aggregate_type" to "notification_intent",
                "aggregate_id" to intent,"aggregate_version" to revision,"occurred_at" to now.toString(),"payload" to payload))
            repeat(2) { events.handle("cookie.events.$type.v1",snapshot) }
            scheduler.process(user)
        }
        change(1,true)
        val occurrence = jdbc.queryForObject("SELECT id FROM reminder_occurrences WHERE user_id=?",UUID::class.java,user)!!
        fun eligible() = eligibility.isEligible(user,kind,occurrence,now)
        change(2,true,1200)
        change(1,true)
        fun expiry() = jdbc.queryForObject("SELECT expires_at FROM delivery_jobs WHERE occurrence_id=?",
            Timestamp::class.java,occurrence)!!.toInstant()
        check(expiry()==now.plusSeconds(1200))
        jdbc.update("UPDATE delivery_jobs SET status='EXPIRED',last_code='EXPIRED',finished_at=now() WHERE occurrence_id=?",occurrence)
        change(3,true,1800)
        check(status()=="PENDING" && expiry()==now.plusSeconds(1800))
        check(eligible())
        repository.updateSettings(user,SettingsPatch(mealPlannerEnabled=false))
        check(!eligible())
        repository.updateSettings(user,SettingsPatch(mealPlannerEnabled=true))
        check(eligible())
        change(4,false)
        change(2,true)
        check(!eligible())
        check(jdbc.queryForObject("SELECT count(*) FROM reminder_occurrences",Long::class.java)==1L)
    }

    private fun status() = jdbc.queryForObject("SELECT status FROM delivery_jobs", String::class.java)
    private fun nextDay(now: Instant) = now.atZone(ZoneOffset.UTC).toLocalDate().plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()

    private fun user(food: Boolean, water: Boolean, weigh: Boolean = false, goals: Boolean = false): UUID {
        val user = UUID.randomUUID()
        repository.updateSettings(user, SettingsPatch(timezone = "UTC", foodEnabled = food, waterEnabled = water,
            weighEnabled = weigh, goalWarningEnabled = goals, quietStart = LocalTime.MIDNIGHT, quietEnd = LocalTime.MIDNIGHT))
        val started = Timestamp.from(clock.get().minusSeconds(28_800))
        jdbc.update("UPDATE settings SET scheduling_started_at=?,food_started_at=?,water_started_at=? WHERE user_id=?",
            started, started, started, user)
        repository.registerDevice(user, RegisterDevice(DevicePlatform.IOS, "installation", "token-$user"))
        return user
    }

    private fun dailyUser(kind: ReminderKind): UUID {
        val user = user(food = false, water = false, weigh = kind == ReminderKind.WEIGH, goals = kind != ReminderKind.WEIGH)
        val started = clock.get().atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant()
        jdbc.update("UPDATE settings SET scheduling_started_at=? WHERE user_id=?", Timestamp.from(started), user)
        return user
    }

    private fun dailyCondition(
        user: UUID, kind: ReminderKind, eligible: Boolean, version: Int,
        date: LocalDate = clock.get().atZone(ZoneOffset.UTC).toLocalDate()
    ) {
        val type: String
        val aggregate: String
        val payload: Map<String, Any?>
        if (kind == ReminderKind.WEIGH) {
            type = "health.weight.changed"
            aggregate = "weight"
            payload = if (eligible) mapOf("userId" to user, "measurementId" to user, "deleted" to true)
                else mapOf("userId" to user, "measurementId" to user, "deleted" to false,
                    "measuredAt" to clock.get().minusSeconds(60).toString(), "valueKg" to 70)
        } else {
            type = "progress.day.updated"
            aggregate = "progress_day"
            val consumed = if (kind == ReminderKind.CALORIES_EXCEEDED) {
                if (eligible) 2401 else 2400
            } else {
                if (eligible) 2199 else 2200
            }
            payload = mapOf("userId" to user, "localDate" to date.toString(),
                "timezone" to "UTC", "calories" to mapOf("consumed" to consumed, "low" to 2200, "high" to 2400,
                    "goalState" to "RANGE", "goalId" to user, "goalRevision" to 1, "cheatDay" to false),
                "water" to mapOf("consumedMl" to null, "targetMl" to null))
        }
        val wireVersion = if (type == "progress.day.updated") 2 else 1
        events.handle("cookie.events.$type.v$wireVersion", mapper.writeValueAsBytes(mapOf(
            "event_id" to UUID.randomUUID(), "event_type" to type, "event_version" to wireVersion,
            "producer" to NotificationEventHandler.PRODUCERS.getValue(type), "aggregate_type" to aggregate,
            "aggregate_id" to user, "aggregate_version" to version, "occurred_at" to clock.get().toString(),
            "payload" to payload)))
    }

    private fun meal(user: UUID, meal: UUID, eatenAt: Instant?, version: Int, eventId: UUID = UUID.randomUUID()) {
        val type = when {
            eatenAt == null -> "nutrition.meal.deleted"
            version == 1 -> "nutrition.meal.created"
            else -> "nutrition.meal.updated"
        }
        val payload = mutableMapOf<String, Any>("userId" to user, "mealId" to meal)
        if (eatenAt != null) payload["eatenAt"] = eatenAt.toString()
        events.handle("cookie.events.$type.v1", mapper.writeValueAsBytes(mapOf(
            "event_id" to eventId, "event_type" to type, "event_version" to 1,
            "producer" to "nutrition", "aggregate_type" to "meal",
            "aggregate_id" to meal, "aggregate_version" to version, "occurred_at" to clock.get().toString(),
            "payload" to payload)))
    }

    companion object {
        @Container @JvmStatic val postgres = PostgreSQLContainer("postgres:18.6-alpine3.24")
    }
}
