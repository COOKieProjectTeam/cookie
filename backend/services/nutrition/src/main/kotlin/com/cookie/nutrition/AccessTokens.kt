package com.cookie.nutrition

import com.cookie.platform.web.security.IdentityAccessTokenVerifier
import com.cookie.platform.web.security.IdentityAuthenticationUnavailable
import com.cookie.platform.web.security.InvalidIdentityAccessToken
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import tools.jackson.databind.ObjectMapper
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.util.UUID

/** One verifier per check so atomic replacement of the mounted JWKS is visible immediately. */
@Component
class AccessTokens(private val properties: NutritionProperties) {
    private fun verifier() = IdentityAccessTokenVerifier(
        source = {
            val bytes = Files.newInputStream(Path.of(properties.jwksPath)).use { it.readNBytes(65537) }
            require(bytes.size <= 65536)
            bytes.decodeToString(throwOnInvalidSequence = true)
        },
        issuer = properties.issuer,
        audience = properties.audience,
        clock = Clock.systemUTC(),
        rejectWhitespace = true,
    )

    fun ready(): Boolean = verifier().apply { refresh() }.ready()

    fun verify(raw: String): UUID = try {
        verifier().verify(raw)
    } catch (_: InvalidIdentityAccessToken) {
        throw NutritionFailure(401, "UNAUTHORIZED")
    } catch (_: IdentityAuthenticationUnavailable) {
        throw NutritionFailure(503, "AUTHENTICATION_UNAVAILABLE")
    }
}

class AuthenticationFilter(private val tokens: AccessTokens,private val mapper: ObjectMapper): OncePerRequestFilter() {
    override fun shouldNotFilter(request: HttpServletRequest) = request.requestURI in setOf("/healthz","/readyz")
    override fun doFilterInternal(request: HttpServletRequest,response: HttpServletResponse,chain: FilterChain) {
        try {
            val raw = request.getHeaders("Authorization").toList().singleOrNull()
                ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)
                ?: throw NutritionFailure(401, "UNAUTHORIZED")
            request.setAttribute("nutrition.user",tokens.verify(raw))
            request.setAttribute("nutrition.token",raw)
            response.setHeader("Cache-Control", "private, no-store")
            if(request.method in setOf("POST","PATCH")) {
                val body=try { mapper.readTree(request.inputStream) } catch (_: Exception) { invalid() }
                if(body==null || !body.isObject) invalid()
                request.setAttribute("nutrition.body",body)
            }
        } catch (e: NutritionFailure) {
            response.status=e.status;response.contentType="application/json"
            if(e.status==401) response.setHeader("WWW-Authenticate","Bearer")
            response.writer.write("{\"code\":\"${e.code}\",\"message\":\"${e.code}\"}");return
        }
        chain.doFilter(request,response)
    }
}
