package com.cookie.web_bff.session

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.mock.env.MockEnvironment
import java.util.Base64
import java.util.UUID
import javax.crypto.AEADBadTagException

class SessionSecretsTest {
    private val master = ByteArray(32) { it.toByte() }
    private val site = SessionSecrets(master, "site", "https://site.localhost")

    @Test
    fun credentialsAreBoundToSessionPurposeAndRealm() {
        val admin = SessionSecrets(master, "admin", "https://admin.localhost")
        val cookie = randomId()
        val id = site.hash(cookie)!!
        val cipher = site.seal(id, "refresh", "synthetic")
        assertNotEquals(admin.hash(cookie), id)
        assertFalse(admin.csrfKey.encoded.contentEquals(site.csrfKey.encoded))
        assertEquals("synthetic", site.open(id, "refresh", cipher))
        assertFalse(site.seal(id, "refresh", "synthetic").contentEquals(cipher))
        assertThrows<AEADBadTagException> { site.open("other", "refresh", cipher) }
        assertThrows<AEADBadTagException> { site.open(id, "access", cipher) }
        assertThrows<AEADBadTagException> { admin.open(id, "refresh", cipher) }
        cipher[5] = cipher[5].inc()
        assertThrows<AEADBadTagException> { site.open(id, "refresh", cipher) }
    }

    @Test
    fun configurationRejectsAmbiguousRealmsAndDemoOutsideLocalSite() {
        val env = MockEnvironment()
            .withProperty("web-bff.key", Base64.getEncoder().encodeToString(master))
            .withProperty("web-bff.origin", "https://site.localhost:8443")
            .withProperty("web-bff.realm", "site")
            .withProperty("web-bff.demo-password", randomId())
        assertEquals("__Host-web", SessionConfiguration(env).browserSettings().cookieName)
        env.setProperty("web-bff.realm", "admin")
        assertThrows<IllegalArgumentException> { SessionConfiguration(env) }
        env.setProperty("web-bff.demo-password", "")
        env.setProperty("web-bff.origin", "https://admin.localhost:8443")
        assertEquals("__Host-admin", SessionConfiguration(env).browserSettings().cookieName)
        env.setProperty("web-bff.realm", "other")
        assertThrows<IllegalArgumentException> { SessionConfiguration(env) }
        env.setProperty("web-bff.realm", "site")
        for (invalid in listOf("http://site.localhost", "https://host/path", "https://user@host", "https://host?bad")) {
            env.setProperty("web-bff.origin", invalid)
            assertThrows<IllegalArgumentException> { SessionConfiguration(env) }
        }
        env.setProperty("web-bff.origin", "https://example.invalid")
        env.setProperty("web-bff.demo-password", randomId())
        assertThrows<IllegalArgumentException> { SessionConfiguration(env) }
    }

    @Test
    fun syntheticIdentityRequiresOptInAndPreservesSuccessorAcrossRetries() {
        val email = "demo@example.invalid"
        val password = randomId()
        assertThrows<LoginDenied> { DemoIdentity("", site).login(email, "") }
        val demo = DemoIdentity(password, site)
        assertThrows<LoginDenied> { demo.login("other@example.invalid", password) }
        assertThrows<LoginDenied> { demo.login(email, "wrong") }
        val pair = demo.login(email, password)
        val key = UUID.randomUUID()
        val successor = demo.refresh(pair.refresh, key)
        assertNotEquals(pair.refresh, successor.refresh)
        assertEquals(successor.refresh, DemoIdentity(password, site).refresh(pair.refresh, key).refresh)
    }
}
