package com.cookie.mobile

import com.cookie.mobile.generated.api.AuthApi
import com.cookie.mobile.generated.api.EmailActionsApi
import com.sun.net.httpserver.HttpServer
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

class EmailFlowTest {
    private val id = Uuid.random()
    private val code = "001234"
    private val base = "https://example.test/verify"
    private val token = "v1e.$id.$id." + "A".repeat(43)
    private fun fragment(action: String) = "#action=$action&challengeId=$id&code=$code"

    @Test fun onlyTrustedLinksWithOneUnambiguousPurposeAreAccepted() {
        val link = base + fragment("signup")
        val signup = assertIs<EmailVerification.Signup>(parseEmailLink(link, base))
        assertEquals(code, signup.code)
        assertFalse(signup.toString().contains(code))
        assertIs<EmailVerification.Reset>(parseEmailFragment(fragment("reset")))
        assertNull(parseEmailFragment(fragment("change").drop(1)))
        val legacy = assertIs<EmailVerification.Legacy>(parseEmailLink("$base#token=$token", base))
        assertFalse(legacy.toString().contains(token))
        listOf(
            link.replace("https:", "http:"),
            link.replace("example.test", "example.test.evil"),
            link.replace("example.test", "example.test@evil"),
            link.replace("#", "?"),
            "$link&code=$code",
            "$link&token=$token",
            "$link#",
            link.replace(code, "１２３４５６"),
            link.replace(code, "00123456"),
            link.replace(code, "12345"),
            link.replace(code, "0000000"),
            link.replace(id.toString(), "not-a-uuid"),
            link.replace("signup", "login"),
            "$base#token=" + token.dropLast(1) + "B",
            "$base#token=$token&code=$code",
        ).forEach { assertNull(parseEmailLink(it, base)) }
    }

    @Test fun manualCodesRequireExactlySixAsciiDigitsForEveryAction() {
        EmailPurpose.entries.forEach { purpose ->
            val pending = PendingEmail(purpose, id, Instant.parse("2099-01-01T00:00:00Z"))
            assertNotNull(pending.verification(code))
            listOf("", "12345", "1234567", "00123456", "１２３４５６", " 01234", "00123a").forEach {
                assertNull(pending.verification(it))
            }
        }
    }

    @Test fun emailChangesNeverUseLinks() {
        listOf(code, "00123456").forEach {
            assertNull(parseEmailLink(base + fragment("change").replace(code, it), base))
        }
    }

    @Test fun generatedClientsKeepProofsOutOfStorageAndHandleRestartsAndOtherDevices() = runBlocking {
        val calls = ConcurrentLinkedQueue<Request>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/auth") { exchange ->
            val path = exchange.requestURI.path.removePrefix("/v1/auth/")
            val body = Json.parseToJsonElement(exchange.requestBody.bufferedReader().use { it.readText() }).jsonObject
            calls.add(Request(path, exchange.requestHeaders.getFirst("Authorization"),
                body.mapValues { it.value.jsonPrimitive.content }))
            val (status, response) = when {
                body["code"]?.jsonPrimitive?.content == "000000" ->
                    400 to """{"code":"INVALID_VERIFICATION_TOKEN","message":"sensitive test value"}"""
                path.endsWith("/start") -> 202 to """{"challengeId":"$id","expiresAt":"2099-01-01T00:00:00Z"}"""
                path == "password/reset/complete" && body["secondFactor"] == null ->
                    401 to """{"code":"SECOND_FACTOR_REQUIRED","message":"sensitive test value"}"""
                else -> 204 to ""
            }
            exchange.responseHeaders.set("Content-Type", "application/json")
            val bytes = response.toByteArray()
            exchange.sendResponseHeaders(status, if (status == 204) -1 else bytes.size.toLong())
            exchange.responseBody.use { if (bytes.isNotEmpty()) it.write(bytes) }
        }
        server.start()
        val engine = CIO.create()
        try {
            val url = "http://127.0.0.1:" + server.address.port + "/v1"
            val public = EmailActionsApi(url, engine)
            val legacy = AuthApi(url, engine)
            val authorized = EmailActionsApi(url, engine).also { it.setBearerToken("test-access") }
            val store = MemoryStore()
            val original = EmailFlow(public, legacy, store)
            val restarted = EmailFlow(public, legacy, store)
            val otherDevice = EmailFlow(public, legacy, MemoryStore())
            val email = "test@example.org"
            val password = "a local test password"
            val pending = original.startSignup(email, "ru")
            assertEquals(id, pending.challengeId)
            assertFalse(pending.toString().contains(email))
            assertEquals(setOf("email", "locale"), calls.remove().fields.keys)
            assertNotNull(restarted.restore(EmailPurpose.SIGNUP))
            val signup = assertIs<EmailVerification.Signup>(parseEmailFragment(fragment("signup")))
            val expired = assertIs<EmailVerification.Signup>(parseEmailFragment(fragment("signup").replace(code, "000000")))
            val invalid = assertFailsWith<AuthFailure> { otherDevice.completeSignup(expired, password) }
            assertEquals("INVALID_VERIFICATION_TOKEN", invalid.code)
            calls.remove()
            otherDevice.completeSignup(signup, password)
            val registration = calls.remove()
            assertEquals("email/signup/complete", registration.path)
            assertEquals(code, registration.fields["code"])
            assertEquals(password, registration.fields["newPassword"])
            assertNull(registration.bearer)

            original.startPasswordReset(email)
            assertEquals("password/reset/start", calls.remove().path)
            val restored = assertNotNull(restarted.restore(EmailPurpose.RESET))
            assertNull(restored.verification("12345"))
            val reset = assertIs<EmailVerification.Reset>(restored.verification(code))
            val failure = assertFailsWith<AuthFailure> { restarted.completePasswordReset(reset, password) }
            assertEquals("SECOND_FACTOR_REQUIRED", failure.code)
            assertFalse(failure.toString().contains("sensitive"))
            assertNull(failure.cause)
            assertNotNull(restarted.restore(EmailPurpose.RESET))
            assertEquals("password/reset/complete", calls.remove().path)
            restarted.completePasswordReset(reset, password, "123456")
            assertEquals("123456", calls.remove().fields["secondFactor"])
            assertNull(restarted.restore(EmailPurpose.RESET))

            listOf(null, "123456").forEach { factor ->
                original.startEmailChange(authorized, email, password, factor)
                val start = calls.remove()
                assertEquals("email/change/start", start.path)
                assertEquals("Bearer test-access", start.bearer)
                assertEquals(factor, start.fields["secondFactor"])
                val receipt = assertNotNull(restarted.restore(EmailPurpose.CHANGE))
                val change = assertIs<EmailVerification.Change>(receipt.verification(code))
                restarted.completeEmailChange(authorized, change)
                val completion = calls.remove()
                assertEquals("email/change/complete", completion.path)
                assertEquals("Bearer test-access", completion.bearer)
                assertEquals(mapOf("challengeId" to id.toString(), "code" to code), completion.fields)
                assertNull(original.restore(EmailPurpose.CHANGE))
            }

            val old = assertIs<EmailVerification.Legacy>(parseEmailFragment("#token=$token"))
            assertEquals("LEGACY_PROOF_REQUIRED", assertFailsWith<AuthFailure> {
                otherDevice.confirmLegacy(old)
            }.code)
            assertTrue(calls.isEmpty())
            val proof = "A".repeat(42) + "E"
            store.proofs[id] = proof
            restarted.confirmLegacy(old)
            val confirmation = calls.remove()
            assertEquals("email/verification/confirm", confirmation.path)
            assertEquals(proof, confirmation.fields["registrationProof"])
            assertEquals(token, confirmation.fields["token"])
            assertNull(confirmation.bearer)
            assertTrue(store.proofs.isEmpty())

            store.save(PendingEmail(EmailPurpose.RESET, id, Instant.fromEpochSeconds(0)))
            assertNull(original.restore(EmailPurpose.RESET))
            assertNull(store.load(EmailPurpose.RESET))
            store.failure = IllegalStateException("private storage detail")
            val offline = assertFailsWith<AuthFailure> { original.restore(EmailPurpose.SIGNUP) }
            assertFalse(offline.toString().contains("private"))
            assertNull(offline.cause)
            val cancelled = CancellationException("cancelled")
            store.failure = cancelled
            assertSame(cancelled, assertFailsWith<CancellationException> { original.restore(EmailPurpose.RESET) })
        } finally {
            engine.close()
            server.stop(0)
        }
    }

    private class Request(val path: String, val bearer: String?, val fields: Map<String, String>)

    private class MemoryStore : SecureEmailStore {
        private val receipts = mutableMapOf<EmailPurpose, PendingEmail>()
        val proofs = mutableMapOf<Uuid, String>()
        var failure: Exception? = null

        override suspend fun load(purpose: EmailPurpose): PendingEmail? {
            failure?.let { throw it }
            return receipts[purpose]
        }

        override suspend fun save(receipt: PendingEmail) {
            receipts[receipt.purpose] = receipt
        }

        override suspend fun remove(purpose: EmailPurpose, challengeId: Uuid) {
            if (receipts[purpose]?.challengeId == challengeId) receipts.remove(purpose)
        }

        override suspend fun legacyProof(attemptId: Uuid) = proofs[attemptId]
        override suspend fun removeLegacyProof(attemptId: Uuid) {
            proofs.remove(attemptId)
        }
    }
}
