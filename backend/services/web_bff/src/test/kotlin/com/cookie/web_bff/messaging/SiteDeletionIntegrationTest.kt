package com.cookie.web_bff.messaging

import com.cookie.web_bff.generated.browser.model.BrowserAccountDeletionRequest
import com.cookie.web_bff.http.BrowserJson
import com.cookie.web_bff.http.BrowserController
import com.cookie.web_bff.http.DELETION_COOKIE
import com.cookie.web_bff.session.*
import com.sun.net.httpserver.HttpServer
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.nats.client.Nats
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

@Tag("integration")
@Testcontainers
class SiteDeletionIntegrationTest {
    companion object {
        class NatsContainer : GenericContainer<NatsContainer>("nats:2.14.6-alpine")

        @Container @JvmStatic val nats = NatsContainer().withCommand("-js").withExposedPorts(4222)
        @Container @JvmStatic val postgres = PostgreSQLContainer("postgres:18.6")
            .withUsername("owner").withDatabaseName("web_bff_site")
        private val master = ByteArray(32) { it.toByte() }
        private val origin = "https://site.localhost"
        private val binding = StoreBinding("site", origin, master)
        private val mapper = JsonMapper.builder().findAndAddModules().also(BrowserJson()::customize).build()
        private lateinit var owner: JdbcTemplate
        private lateinit var source: DriverManagerDataSource

        @BeforeAll @JvmStatic
        fun migrate() {
            val admin = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
            val password = randomId()
            owner = JdbcTemplate(admin)
            owner.execute("CREATE ROLE web_bff_app LOGIN PASSWORD '$password'")
            binding.migrate(admin)
            source = DriverManagerDataSource(postgres.jdbcUrl, "web_bff_app", password)
        }
    }

    private val db = JdbcTemplate(source)
    private val store = SessionStore(db, JdbcTransactionManager(source), SessionSecrets(master, "site", origin))
    private val handler = SiteDeletion(source, binding, mapper)
    private val account = UUID.randomUUID()
    private val request = UUID.randomUUID()
    private val marker = randomId()
    private val password = BrowserAccountDeletionRequest("password")
    private val instant = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS).toString()

    private fun login(id: UUID = account): AuthorizedSession {
        val attempt = store.intents.claim(store.intents.prepare(null))
        val credentials = Credentials("access", "refresh", 120, 600, id, UUID.randomUUID())
        val result = store.intents.finish(attempt, credentials, store)
        return checkNotNull(store.snapshot(checkNotNull(result.cookie)))
    }

    private fun event(
        id: UUID = UUID.randomUUID(),
        producer: String = "identity",
        aggregate: UUID = account,
        deletion: UUID = request,
    ) = """
        {"event_id":"$id","event_type":"account.deletion.requested","event_version":1,
         "producer":"$producer","aggregate_type":"account","aggregate_id":"$aggregate","occurred_at":"$instant",
         "payload":{"accountId":"$account","deletionRequestId":"$deletion","requestedAt":"$instant"}}
    """.trimIndent().encodeToByteArray()

    private fun count(table: String) = db.queryForObject("SELECT count(*) FROM web_bff.$table", Int::class.java)

    @AfterEach
    fun clean() {
        server?.stop(0)
        owner.execute("TRUNCATE web_bff.login_intents, web_bff.sessions, web_bff.email_changes, web_bff.locale_commands, web_bff.deletion_receipts, web_bff.receipt_limits")
    }

    @Test
    fun onlyLiveSiteRegistersTheDeletionConsumer() {
        fun registered(realm: String, origin: String): Boolean = AnnotationConfigApplicationContext().use { context ->
            context.environment = MockEnvironment()
                .withProperty("web-bff.realm", realm)
                .withProperty("web-bff.identity-origin", origin)
            context.register(SiteDeletionConsumer::class.java)
            context.containsBeanDefinition("siteDeletionConsumer")
        }
        assertTrue(registered("site", "http://identity:8080"))
        assertFalse(registered("site", ""))
        assertFalse(registered("admin", "http://identity:8080"))
    }

    @Test
    fun jetStreamErasesOnlyTheTargetAndQuarantinesInvalidMessages() {
        val first = login()
        login()
        val other = login(UUID.randomUUID())
        db.update("INSERT INTO web_bff.email_changes VALUES (?, ?, now())", first.hash, UUID.randomUUID())
        val env = MockEnvironment().apply {
            setActiveProfiles("test")
            setProperty("web-bff.nats-url", "nats://${nats.host}:${nats.getMappedPort(4222)}")
            setProperty("web-bff.nats-provision-local", "true")
        }
        val metrics = SimpleMeterRegistry()
        val consumer = SiteDeletionConsumer(env, source, binding, mapper, metrics)
        val message = event()
        try {
            consumer.poll()
            Nats.connect(env.getRequiredProperty("web-bff.nats-url")).use { connection ->
                val js = connection.jetStream()
                listOf(event(producer = "user"), event(aggregate = other.account), message, message).forEach {
                    js.publish(SiteDeletion.SUBJECT, it)
                }
                consumer.poll()
            }
            assertEquals(2.0, metrics.counter("cookie.web_bff.deletion.quarantined").count())
            assertEquals(1.0, metrics.counter("cookie.web_bff.deletion.duplicates").count())
            assertEquals(0.0, metrics.counter("cookie.web_bff.deletion.failed").count())
        } finally {
            consumer.close()
        }
        assertEquals(2, count("message_quarantine"))
        assertEquals(1, count("sessions"))
        assertEquals(1, count("login_intents"))
        assertEquals(0, count("email_changes"))
        assertEquals(other.hash, db.queryForObject("SELECT session_hash FROM web_bff.sessions", String::class.java))
        assertThrows<LoginDenied> { login() }
        assertThrows<DataAccessException> {
            db.update("INSERT INTO web_bff.login_intents VALUES (?, now(), now(), ?)", randomId(), first.hash)
        }
        assertThrows<DataAccessException> { db.update("DELETE FROM web_bff.account_tombstones") }
        assertThrows<InvalidSiteDeletion> { handler.handle(SiteDeletion.SUBJECT, event(deletion = UUID.randomUUID())) }
        assertEquals(1, count("sessions"))
    }

    @Test
    fun sessionInsertWaitingOnErasureReadsTheCommittedTombstone() {
        Executors.newSingleThreadExecutor().use { pool ->
            val inserted = store.tx.execute {
                db.queryForList(
                    "SELECT pg_advisory_xact_lock(hashtextextended('web_bff:account:' || ?::text, 0))", account,
                )
                val future = pool.submit<Boolean> {
                    assertThrows<LoginDenied> {
                        store.create(Credentials("access", "refresh", 120, 600, account, UUID.randomUUID()), Instant.now())
                    }
                    true
                }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (db.queryForObject(
                        "SELECT EXISTS(SELECT FROM pg_locks WHERE locktype='advisory' AND NOT granted)",
                        Boolean::class.java,
                    ) != true
                ) {
                    check(System.nanoTime() < deadline)
                    Thread.sleep(25)
                }
                db.update("INSERT INTO web_bff.account_tombstones VALUES (?, ?, now())", account, request)
                future
            }
            assertTrue(checkNotNull(inserted).get(5, TimeUnit.SECONDS))
        }
        assertEquals(0, count("sessions"))
    }

    private data class Call(val path: String, val secret: String, val key: String?, val auth: String?)
    private val calls = CopyOnWriteArrayList<Call>()
    private var server: HttpServer? = null
    private lateinit var site: SiteIdentity

    private fun operations(
        nanoTime: () -> Long = System::nanoTime,
        reply: (Call) -> Pair<Int, String>,
    ): DeletionOperations {
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server = http
        http.createContext("/v1/auth/") { exchange ->
            exchange.use {
                val headers = it.requestHeaders
                val call = Call(it.requestURI.path.substringAfterLast('/'),
                    mapper.readTree(it.requestBody).required("statusSecret").asString(),
                    headers.getFirst("Idempotency-Key"), headers.getFirst("Authorization"))
                calls.add(call)
                val (code, json) = reply(call)
                if (code == 429) it.responseHeaders.add("Retry-After", "90")
                if (code == 503) it.responseHeaders.add("Retry-After", "17")
                if (code == 404 && json.isEmpty()) it.responseHeaders.add("Cache-Control", "no-store")
                it.responseHeaders.add("Content-Type", "application/json")
                val body = json.encodeToByteArray()
                it.sendResponseHeaders(code, body.size.toLong())
                it.responseBody.write(body)
            }
        }
        http.start()
        val env = MockEnvironment().apply {
            setActiveProfiles("test")
            setProperty("web-bff.identity-origin", "http://127.0.0.1:${http.address.port}")
            setProperty("web-bff.user-origin", "http://127.0.0.1:${http.address.port}")
            setProperty("web-bff.issuer", "https://api.cookie.app")
            setProperty("web-bff.audience", "cookie-api")
        }
        site = SiteIdentity(env, mapper)
        return DeletionOperations(store, site, nanoTime)
    }

    private fun accepted(id: UUID = request, available: Boolean = true) = 202 to """
        {"deletionRequestId":"$id","status":"DELETION_PENDING","requestedAt":"$instant","statusAvailable":$available}
    """
    private fun receipt(id: UUID) = 200 to """
        {"deletionRequestId":"$id","status":"DELETED","requestedAt":"$instant","completedAt":"$instant"}
    """

    @Test
    fun rateLimitReusesBothSecretsAndRejectsAnEarlyRetry() {
        val session = login()
        val ops = operations { if (calls.size == 1) 429 to "{}" else accepted() }
        assertEquals(90L, assertThrows<ApiFailure> { ops.request(marker, session, password) }.delay)
        assertEquals(429, assertThrows<ApiFailure> { ops.request(marker, session, password) }.status)
        assertEquals(1, calls.size)
        db.update("UPDATE web_bff.deletion_receipts SET retry_at=now()")
        assertTrue(ops.request(marker, session, password).statusAvailable)
        assertEquals(2, calls.size)
        assertEquals(calls.first(), calls.last())
        assertNotNull(calls.first().key)
        assertEquals(43, calls.first().secret.length)
        assertEquals(0, count("sessions"))
        assertTrue(db.queryForObject(
            "SELECT accepted AND account_id IS NULL AND retry_key_cipher IS NULL FROM web_bff.deletion_receipts",
            Boolean::class.java,
        ) == true)
    }

    @Test
    fun inconclusiveResponseRequiresStatusLookupBeforeReplayAndOnlyTheSameBrowserCanCheck() {
        val session = login()
        val ops = operations {
            when (calls.size) {
                1 -> 202 to "{"
                2 -> 404 to ""
                3 -> accepted()
                else -> receipt(request)
            }
        }
        assertThrows<SessionUnavailable> { ops.request(marker, session, password) }
        db.update("UPDATE web_bff.deletion_receipts SET retry_at=now()")
        ops.request(marker, session, password)
        assertEquals(calls[0], calls[2])
        assertEquals(Call("account-deletion-status", calls[0].secret, null, null), calls[1])
        assertEquals(403, assertThrows<ApiFailure> { ops.status(null) }.status)
        assertTrue(ops.status(randomId()).receipts.isEmpty())
        assertEquals(3, calls.size)
        assertEquals(request, ops.status(marker).receipts.single().deletionRequestId)
    }

    @Test
    fun unavailableLookupDoesNotDropAnotherAccountReceiptOrTheUnknownOne() {
        val second = UUID.randomUUID()
        val ops = operations { call ->
            when (calls.size) {
                1 -> accepted()
                2, 3 -> 503 to "{}"
                else -> receipt(if (call.secret == calls.first().secret) request else second)
            }
        }
        ops.request(marker, login(), password)
        assertThrows<SessionUnavailable> { ops.request(marker, login(UUID.randomUUID()), password) }
        assertNotEquals(calls[0].secret, calls[1].secret)
        val partial = ops.status(marker)
        assertTrue(partial.uncertain)
        assertEquals(second, partial.receipts.single().deletionRequestId)
        val resolved = ops.status(marker)
        assertFalse(resolved.uncertain)
        assertEquals(listOf(request, second), resolved.receipts.map { it.deletionRequestId })
        assertEquals(2, count("deletion_receipts"))
        db.update("""UPDATE web_bff.deletion_receipts SET secret_cipher=?
                     WHERE receipt_id=(SELECT receipt_id FROM web_bff.deletion_receipts ORDER BY created_at LIMIT 1)""",
            byteArrayOf(1))
        val damaged = ops.status(marker)
        assertTrue(damaged.uncertain)
        assertEquals(second, damaged.receipts.single().deletionRequestId)
    }

    @Test
    fun partialStatusStopsOnRateLimitAndOtherReplicaWaitsBeforeNextLookup() {
        val ids = List(3) { UUID.randomUUID() }
        val ops = operations { call ->
            when {
                call.path == "account-deletion-requests" -> accepted(ids[calls.size - 1])
                calls.size == 5 -> 429 to "{}"
                else -> receipt(ids[calls.indexOfFirst { it.secret == call.secret }])
            }
        }
        repeat(3) { ops.request(marker, login(UUID.randomUUID()), password) }
        val response = statusResponse()
        val partial = requireNotNull(response.body)
        assertEquals(200, response.statusCode.value())
        assertEquals("90", response.headers.getFirst("Retry-After"))
        assertTrue(partial.uncertain)
        assertEquals(listOf(ids.first()), partial.receipts.map { it.deletionRequestId })
        assertEquals(5, calls.size)
        val other = DeletionOperations(SessionStore(db, JdbcTransactionManager(source), store.secrets), site)
        val limited = assertThrows<ApiFailure> { other.status(marker) }
        assertEquals(429, limited.status)
        assertTrue(limited.delay in 80L..90L)
        assertEquals(5, calls.size)
        db.update("UPDATE web_bff.receipt_limits SET expires_at=now()")
        SessionService(store, site, true).maintain()
        assertEquals(0, count("receipt_limits"))
        assertFalse(other.status(marker).uncertain)
        assertEquals(calls[2].secret, calls[5].secret)
    }

    private fun statusResponse() = run {
        val request = MockHttpServletRequest().apply { setCookies(Cookie(DELETION_COOKIE, marker)) }
        val settings = BrowserSettings(false, origin, "__Host-web", store.secrets.csrfKey, true)
        BrowserController(request, settings, SessionService(store, site, true)).getBrowserDeletionStatus("test")
    }

    @Test
    fun blockedReceiptRechecksPauseCommittedByAnotherReplicaBeforeDispatch() {
        val firstLookup = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val secondMarker = randomId()
        val ops = operations { call ->
            when {
                call.path == "account-deletion-requests" -> accepted()
                calls.size == 4 -> {
                    firstLookup.countDown()
                    check(resume.await(5, TimeUnit.SECONDS))
                    receipt(request)
                }
                call.secret == calls[2].secret -> 429 to "{}"
                else -> receipt(UUID.randomUUID())
            }
        }
        repeat(2) { ops.request(marker, login(UUID.randomUUID()), password) }
        ops.request(secondMarker, login(), password)
        val other = DeletionOperations(SessionStore(db, JdbcTransactionManager(source), store.secrets), site)
        Executors.newFixedThreadPool(2).use { pool ->
            val result = pool.submit<Boolean> { ops.status(marker).uncertain }
            assertTrue(firstLookup.await(5, TimeUnit.SECONDS))
            store.tx.executeWithoutResult {
                db.queryForList(
                    """SELECT receipt_id FROM web_bff.deletion_receipts WHERE browser_hash=?
                       AND last_checked_at IS NULL FOR UPDATE""", store.secrets.hash(marker),
                ).single()
                resume.countDown()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (db.queryForObject(
                        "SELECT EXISTS(SELECT FROM pg_locks WHERE NOT granted AND locktype='transactionid')",
                        Boolean::class.java,
                    ) != true
                ) {
                    check(System.nanoTime() < deadline)
                    Thread.sleep(25)
                }
                val blocked = pool.submit<Int> { assertThrows<ApiFailure> { other.status(secondMarker) }.status }
                assertEquals(429, blocked.get(5, TimeUnit.SECONDS))
            }
            assertTrue(result.get(5, TimeUnit.SECONDS))
        }
        assertEquals(5, calls.size)
        assertEquals(1, db.queryForObject(
            "SELECT count(*) FROM web_bff.deletion_receipts WHERE last_checked_at IS NULL", Int::class.java,
        ))
    }

    @Test
    fun receiptCooldownIsSharedAcrossMarkersAtOneAddressAndIsolatedFromOtherAddresses() {
        val second = randomId()
        val ops = operations { call ->
            when {
                call.path == "account-deletion-requests" -> accepted()
                calls.size == 3 -> 429 to "{}"
                else -> receipt(request)
            }
        }
        ops.request(marker, login(), password)
        ops.request(second, login(UUID.randomUUID()), password)
        fun checkFrom(ip: String, cookie: String) = try {
            val request = MockHttpServletRequest().apply {
                remoteAddr = ip
                addHeader("X-Forwarded-For", randomId())
            }
            RequestContextHolder.setRequestAttributes(ServletRequestAttributes(request))
            DeletionOperations(store, site).status(cookie)
        } finally { RequestContextHolder.resetRequestAttributes() }
        assertEquals(429, assertThrows<ApiFailure> { checkFrom("192.0.2.1", marker) }.status)
        assertEquals(429, assertThrows<ApiFailure> { checkFrom("192.0.2.1", second) }.status)
        assertEquals(3, calls.size)
        assertFalse(checkFrom("192.0.2.2", second).uncertain)
        assertEquals(4, calls.size)
    }

    @Test
    fun slowFailuresCannotStarveANewReceiptAndFullOutagesCarryRetryAfter() {
        val now = AtomicLong()
        val ids = List(3) { UUID.randomUUID() }
        val ops = operations(now::get) { call ->
            if (call.path == "account-deletion-requests") {
                accepted(ids[calls.size - 1])
            } else {
                now.addAndGet(TimeUnit.SECONDS.toNanos(3))
                when {
                    calls.size > 7 -> 429 to "{}"
                    call.secret == calls[2].secret -> receipt(ids[2])
                    else -> 503 to "{}"
                }
            }
        }
        repeat(3) { ops.request(marker, login(UUID.randomUUID()), password) }
        assertEquals(17L, assertThrows<SessionUnavailable> { ops.status(marker) }.retryAfterSeconds)
        assertEquals(5, calls.size)
        val partial = ops.status(marker)
        assertTrue(partial.uncertain)
        assertEquals(ids[2], partial.receipts.single().deletionRequestId)
        assertEquals(calls[2].secret, calls[5].secret)
        val limited = assertThrows<ApiFailure> { ops.status(marker) }
        assertEquals(429, limited.status)
        assertEquals(90L, limited.delay)
        assertEquals(3, count("deletion_receipts"))
    }

    @Test
    fun pendingCanOutliveThirtyDaysAndOnlyCompletionStartsAnAbsoluteThirtyDayWindow() {
        val ops = operations {
            when (calls.size) {
                1 -> accepted()
                2 -> 200 to """{"deletionRequestId":"$request","status":"DELETION_PENDING","requestedAt":"$instant"}"""
                else -> receipt(request)
            }
        }
        ops.request(marker, login(), password)
        db.update("""UPDATE web_bff.deletion_receipts SET created_at=now()-interval '364 days',
                     expires_at=now()+interval '31 days',missing_since=now()-interval '60 days'""")
        assertEquals("DELETION_PENDING", ops.status(marker).receipts.single().status)
        assertTrue(db.queryForObject(
            """SELECT expires_at>now()+interval '394 days' AND missing_since IS NULL
               FROM web_bff.deletion_receipts""", Boolean::class.java,
        ) == true)
        assertEquals("DELETED", ops.status(marker).receipts.single().status)
        ops.renew(marker)
        assertTrue(db.queryForObject(
            "SELECT completed AND expires_at=?::timestamptz+interval '30 days' FROM web_bff.deletion_receipts",
            Boolean::class.java, instant,
        ) == true)
        db.update("UPDATE web_bff.deletion_receipts SET expires_at=now()-interval '1 second'")
        assertTrue(ops.status(marker).receipts.isEmpty())
        store.purgeExpired()
        assertEquals(0, count("deletion_receipts"))
    }

    @Test
    fun expiredUnknownReceiptNeedsTwoAuthoritativeMissesAndSurvivesIntermediateOutages() {
        val ops = operations {
            when (calls.size) {
                1, 3 -> 503 to "{}"
                4 -> 404 to "route unavailable"
                else -> 404 to ""
            }
        }
        assertThrows<SessionUnavailable> { ops.request(marker, login(), password) }
        db.update("UPDATE web_bff.deletion_receipts SET retry_at=now(), created_at=now()-interval '100 days'")
        assertTrue(ops.status(marker).uncertain)
        assertEquals(1, db.update(
            """UPDATE web_bff.deletion_receipts SET missing_since=now()-interval '31 days'
               WHERE missing_since IS NOT NULL AND expires_at>now()+interval '394 days'""",
        ))
        repeat(2) {
            assertThrows<SessionUnavailable> { ops.status(marker) }
            store.purgeExpired()
            assertEquals(1, count("deletion_receipts"))
        }
        assertTrue(ops.status(marker).uncertain)
        store.purgeExpired()
        assertEquals(0, count("deletion_receipts"))
        assertEquals(1, calls.map { it.secret }.distinct().size)
    }

    @Test
    fun duplicateSubmissionCannotRaceTheClaimOrRestoreAnErasedAccount() {
        val first = login()
        val second = login()
        val waiting = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val ops = operations { call ->
            if (call.path == "account-deletion-status") receipt(request) else {
                waiting.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
                accepted()
            }
        }
        Executors.newSingleThreadExecutor().use { pool ->
            val sent = pool.submit<Boolean> { ops.request(marker, first, password).statusAvailable }
            try {
                assertTrue(waiting.await(5, TimeUnit.SECONDS))
                assertEquals(429, assertThrows<ApiFailure> { ops.request(marker, second, password) }.status)
                handler.handle(SiteDeletion.SUBJECT, event())
                assertEquals(0, count("sessions"))
            } finally {
                resume.countDown()
            }
            assertTrue(sent.get(5, TimeUnit.SECONDS))
        }
        assertEquals(1, calls.size)
        assertTrue(db.queryForObject(
            "SELECT account_id IS NULL AND retry_key_cipher IS NULL FROM web_bff.deletion_receipts",
            Boolean::class.java,
        ) == true)
        assertEquals(request, ops.status(marker).receipts.single().deletionRequestId)
    }

    @Test
    fun aRequestWithoutStatusCapabilityDoesNotCreateAnUnresolvableReceipt() {
        val ops = operations { accepted(available = false) }
        assertFalse(ops.request(marker, login(), password).statusAvailable)
        assertTrue(ops.status(marker).receipts.isEmpty())
        assertEquals(0, count("sessions"))
        assertEquals(0, count("deletion_receipts"))
        assertEquals(1, calls.size)
    }

    @Test
    fun erasureRollsBackOnFailureAndDetachedReceiptSurvivesRedeliveryAndLateRequests() {
        val session = login()
        val ops = operations { if (calls.size == 1) 503 to "{}" else receipt(request) }
        assertThrows<SessionUnavailable> { ops.request(marker, session, password) }
        val message = event()
        owner.execute("ALTER TABLE web_bff.deletion_receipts ADD CONSTRAINT blocked CHECK (account_id IS NOT NULL)")
        try {
            assertThrows<DataAccessException> { handler.handle(SiteDeletion.SUBJECT, message) }
            assertEquals(1, count("sessions"))
        } finally {
            owner.execute("ALTER TABLE web_bff.deletion_receipts DROP CONSTRAINT blocked")
        }
        assertTrue(handler.handle(SiteDeletion.SUBJECT, message))
        assertFalse(handler.handle(SiteDeletion.SUBJECT, message))
        assertEquals(0, count("sessions"))
        assertThrows<LoginConflict> { ops.request(marker, session, password) }
        assertEquals(1, calls.size)
        assertEquals(request, ops.status(marker).receipts.single().deletionRequestId)
        assertEquals(calls.first().secret, calls.last().secret)
    }
}
