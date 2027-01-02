package com.cookie.web_bff.http

import com.cookie.web_bff.session.BrowserSettings
import com.cookie.web_bff.session.LoginDenied
import com.cookie.web_bff.session.SessionService
import com.cookie.web_bff.session.SessionUnavailable
import com.cookie.web_bff.session.randomId
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import tools.jackson.databind.json.JsonMapper
import javax.crypto.spec.SecretKeySpec

class BrowserHttpTest {
    private val sessions = mock(SessionService::class.java)
    private val json = JsonMapper.builder().findAndAddModules().also(BrowserJson()::customize).build()

    private inner class Browser(admin: Boolean = false, private val live: Boolean = false) {
        val name = if (admin) "__Host-admin" else "__Host-web"
        val host = if (admin) "admin.localhost:8443" else "site.localhost:8443"
        val origin = "https://$host"
        private val settings = BrowserSettings(admin, origin, name, SecretKeySpec(ByteArray(32), "HmacSHA256"), live)
        private val request = object : MockHttpServletRequest() {
            override fun getCookies(): Array<out Cookie>? =
                (RequestContextHolder.currentRequestAttributes() as ServletRequestAttributes).request.cookies
        }
        private val mvc = MockMvcBuilders.standaloneSetup(BrowserController(request, settings, sessions))
            .setMessageConverters(JacksonJsonHttpMessageConverter(json))
            .addFilters<StandaloneMockMvcBuilder>(BrowserSecurity(settings))
            .build()

        fun expect(builder: MockHttpServletRequestBuilder, status: Int): MockHttpServletResponse {
            val response = mvc.perform(builder.header("Host", host)).andReturn().response
            assertEquals(status, response.status)
            assertEquals("no-store", response.getHeader("Cache-Control"))
            assertNull(response.getHeader("Access-Control-Allow-Origin"))
            if (status >= 400) {
                if (!live) assertTrue(response.contentAsString.isEmpty())
                assertTrue(response.getHeaders("Set-Cookie").isEmpty())
            }
            return response
        }

        fun bootstrap(): MockHttpServletResponse {
            `when`(sessions.anonymousNonce(null)).thenAnswer { randomId() }
            return expect(get("/api/session"), 200).also { clearInvocations(sessions) }
        }

        fun login(bootstrap: MockHttpServletResponse) = post("/api/login")
            .cookie(*bootstrap.cookies)
            .header("X-CSRF-Token", bootstrap.proof())
            .header("Origin", origin)
            .contentType("application/json")
            .content("""{"email":"demo@example.invalid","password":"synthetic"}""")
    }

    private fun MockHttpServletResponse.proof(): String {
        val body = json.readTree(contentAsByteArray)
        assertEquals(setOf("authenticated", "csrfToken"), body.properties().map { it.key }.toSet())
        return body.path("csrfToken").asString().also { assertTrue(it.matches(Regex("[A-Za-z0-9_-]{43}"))) }
    }

    @Test
    fun `anonymous bootstrap login session and logout use host-only cookies and rotate proofs`() {
        val site = Browser()
        val id = randomId()
        `when`(sessions.current(id)).thenReturn(true)
        val anonymous = site.bootstrap()
        val intent = anonymous.cookies.single().value
        `when`(sessions.login("demo@example.invalid", "synthetic", intent)).thenReturn(id)
        assertEquals("__Host-web-csrf", anonymous.cookies.single().name)
        assertFalse(json.readTree(anonymous.contentAsByteArray).path("authenticated").asBoolean())
        val loggedIn = site.expect(site.login(anonymous), 200)
        assertTrue(json.readTree(loggedIn.contentAsByteArray).path("authenticated").asBoolean())
        assertEquals(id, loggedIn.getCookie("__Host-web")?.value)
        assertEquals(2, loggedIn.cookies.size)
        assertFalse(loggedIn.contentAsString.contains(id))
        assertNotEquals(anonymous.proof(), loggedIn.proof())
        assertNotEquals(anonymous.cookies.single().value, loggedIn.getCookie("__Host-web-csrf")?.value)
        for (header in anonymous.getHeaders("Set-Cookie") + loggedIn.getHeaders("Set-Cookie")) {
            assertTrue(header.contains("HttpOnly") && header.contains("Secure"))
            assertTrue(header.contains("SameSite=Strict") && header.contains("Path=/"))
            assertFalse(header.contains("Domain"))
        }
        val current = site.expect(get("/api/session").cookie(*loggedIn.cookies), 200)
        assertEquals(loggedIn.proof(), current.proof())
        assertTrue(json.readTree(current.contentAsByteArray).path("authenticated").asBoolean())
        site.expect(site.login(loggedIn), 409)
        verify(sessions).login("demo@example.invalid", "synthetic", intent)
        val logout = site.expect(
            post("/api/logout").cookie(*loggedIn.cookies).header("Origin", site.origin)
                .header("X-CSRF-Token", loggedIn.proof()), 204,
        )
        verify(sessions).logout(id, loggedIn.getCookie("__Host-web-csrf")!!.value)
        assertTrue(logout.getHeaders("Set-Cookie").isEmpty())
    }

    @Test
    fun `a delayed logout response cannot delete cookies set by a later login`() {
        val site = Browser()
        val anonymous = site.bootstrap()
        val logout = site.expect(
            post("/api/logout").cookie(*anonymous.cookies).header("Origin", site.origin)
                .header("X-CSRF-Token", anonymous.proof()), 204,
        )
        assertTrue(logout.getHeaders("Set-Cookie").isEmpty())
    }

    @Test
    fun `login validates Unicode code points independently of UTF-8 bytes`() {
        val site = Browser()
        val anonymous = site.bootstrap()
        val symbol = String(Character.toChars(0x1f642))
        fun submit(email: String, password: String, status: Int) {
            if (status == 401) `when`(sessions.login(email, password, anonymous.cookies.single().value)).thenThrow(LoginDenied())
            site.expect(site.login(anonymous).content(json.writeValueAsBytes(mapOf("email" to email, "password" to password))), status)
        }
        submit("demo@example.invalid", symbol.repeat(513), 401)
        submit(symbol.repeat(254), symbol.repeat(1024), 401)
        submit(symbol.repeat(255), "test", 400)
        submit("demo@example.invalid", symbol.repeat(1025), 400)
    }

    @Test
    fun `origin and CSRF proof are mandatory and bound to host nonce and current session`() {
        val site = Browser()
        val first = site.bootstrap()
        val other = site.bootstrap()
        for (route in listOf("/api/login", "/api/logout")) {
            fun mutation() = post(route).cookie(*first.cookies)
            fun trusted() = mutation().header("Origin", site.origin)
            site.expect(mutation().header("X-CSRF-Token", first.proof()), 403)
            site.expect(mutation().header("Origin", "https://admin.localhost:8443").header("X-CSRF-Token", first.proof()), 403)
            site.expect(trusted(), 403)
            site.expect(trusted().header("X-CSRF-Token", other.proof()), 403)
            site.expect(trusted().header("X-CSRF-Token", first.proof()).cookie(Cookie(site.name, randomId())), 403)
            site.expect(trusted().header("X-CSRF-Token", first.proof(), first.proof()), 403)
            site.expect(trusted().header("X-CSRF-Token", first.proof()).header("Origin", site.origin), 403)
            site.expect(post(route).header("Origin", site.origin).header("X-CSRF-Token", first.proof()), 403)
        }
        verifyNoInteractions(sessions)
    }

    @Test
    fun `forged identity ambiguous cookies and wrong host never reach session lookup`() {
        val site = Browser()
        val session = Cookie(site.name, randomId())
        for (header in listOf("Authorization", "X-User-Id", "X-Forwarded-User", "X-Role")) {
            site.expect(get("/api/session").cookie(session).header(header, "owner"), 403)
        }
        site.expect(get("/api/session").header("Host", "other.localhost").header("X-Forwarded-Host", site.host), 403)
        site.expect(get("/api/session").header("Sec-Fetch-Site", "cross-site"), 403)
        site.expect(get("/api/session").cookie(session, Cookie(site.name, randomId())), 400)
        site.expect(get("/api/session?userId=owner"), 400)
        site.expect(post("/api/session"), 405)
        site.expect(get("/api/session;param"), 404)
        val admin = Browser(admin = true)
        val foreign = admin.expect(get("/api/session").cookie(session), 200)
        assertFalse(json.readTree(foreign.contentAsByteArray).path("authenticated").asBoolean())
        assertEquals("__Host-admin-csrf", foreign.cookies.single().name)
        admin.expect(admin.login(foreign), 403)
        verifyNoInteractions(sessions)
    }

    @Test
    fun explicitNullRevocationFlagCannotSelectASession() {
        val site = Browser(live = true)
        val initial = site.bootstrap()
        val target = java.util.UUID.randomUUID()
        for (flag in listOf("null", "0", "\"false\"")) {
            site.expect(post("/api/account/sessions/revoke").cookie(*initial.cookies)
                .header("X-CSRF-Token", initial.proof()).header("Origin", site.origin)
                .contentType("application/json")
                .content("""{"currentPassword":"test","sessionId":"$target","all":$flag}"""), 400)
        }
        verifyNoInteractions(sessions)
    }

    @Test
    fun `invalid or ambiguous request bodies are rejected without authentication or reflected values`() {
        val site = Browser()
        val anonymous = site.bootstrap()
        val valid = """{"email":"demo@example.invalid","password":"synthetic"}"""
        for (body in listOf(
            """{"email":"user","password":"s","userId":"owner"}""",
            """{"email":"user","password":"s","password":"s"}""",
            """{"email":"user","password":true}""",
            """{"email":"user","password":""}""",
            """{"email":"user"}""",
            valid + valid,
        )) site.expect(site.login(anonymous).content(body), 400)
        site.expect(site.login(anonymous).content("x".repeat(8193)), 413)
        site.expect(site.login(anonymous).contentType("text/plain"), 415)
        site.expect(post("/api/logout").cookie(*anonymous.cookies).header("Origin", site.origin)
            .header("X-CSRF-Token", anonymous.proof()).content(valid), 400)
        verifyNoInteractions(sessions)
    }

    @Test
    fun `denied login and unavailable session keep cookies and hide provider diagnostics`() {
        val site = Browser()
        val initial = site.bootstrap()
        `when`(sessions.login("demo@example.invalid", "synthetic", initial.cookies.single().value)).thenThrow(LoginDenied())
        site.expect(site.login(initial), 401)
        val id = randomId()
        `when`(sessions.current(id)).thenThrow(SessionUnavailable(9), DataAccessResourceFailureException("private"))
        fun current() = site.expect(get("/api/session").cookie(Cookie(site.name, id)), 503)
        assertEquals("9", current().getHeader("Retry-After"))
        assertEquals("2", current().getHeader("Retry-After"))
    }
}
