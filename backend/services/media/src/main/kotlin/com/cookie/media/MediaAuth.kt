package com.cookie.media

import com.cookie.platform.web.security.IdentityAccessTokenVerifier
import com.cookie.platform.web.security.IdentityAuthenticationUnavailable
import com.cookie.platform.web.security.InvalidIdentityAccessToken
import com.cookie.platform.web.security.InvalidWorkloadToken
import com.cookie.platform.web.security.WorkloadKeysUnavailable
import com.cookie.platform.web.security.WorkloadTokenVerifier
import jakarta.servlet.http.HttpServletRequest
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.util.UUID

@Component
internal class MediaAuth(properties: MediaProperties, clock: Clock) {
    init {
        val issuer = URI.create(properties.issuer)
        require(issuer.scheme == "https" && issuer.host != null && issuer.userInfo == null && issuer.query == null && issuer.fragment == null)
        require(properties.audience.length in 1..255 && properties.audience.none { it.isWhitespace() || it.isISOControl() })
        require(properties.jwksPath.isNotBlank()) { "Media requires an Identity public JWKS file" }
        require(properties.workloadIssuer.isBlank() == properties.workloadJwksPath.isBlank()) {
            "Configure both the workload issuer and the corresponding public JWKS file"
        }
    }

    private val verifier = IdentityAccessTokenVerifier(
        source = {
            val bytes = Files.newInputStream(Path.of(properties.jwksPath)).use { it.readNBytes(65_537) }
            require(bytes.size in 1..65_536)
            bytes.decodeToString(throwOnInvalidSequence = true)
        },
        issuer = properties.issuer,
        audience = properties.audience,
        clock = clock,
        maximumTokenLength = 8_192,
        rejectWhitespace = true,
    ).also { it.refresh() }

    private val workloads = properties.workloadIssuer.takeIf { it.isNotBlank() }?.let {
        WorkloadTokenVerifier(URI.create(it), "media", Path.of(properties.workloadJwksPath), clock)
    }

    @Scheduled(fixedDelay = 240_000)
    fun refresh() = verifier.refresh()
    fun ready(): Boolean = verifier.ready()

    fun owner(request: HttpServletRequest): UUID = verify(bearer(request))

    fun delegatedOwner(request: HttpServletRequest, userToken: String?): UUID {
        val token = bearer(request)
        val workload = try {
            val verifier = workloads ?: throw MediaFailure(503, "WORKLOAD_VERIFICATION_UNAVAILABLE")
            verifier.verify(token)
        } catch (_: InvalidWorkloadToken) {
            throw MediaFailure(401, "INVALID_WORKLOAD_TOKEN")
        } catch (_: WorkloadKeysUnavailable) {
            throw MediaFailure(503, "WORKLOAD_VERIFICATION_UNAVAILABLE")
        }
        if (workload != "nutrition" || userToken.isNullOrBlank() ||
            request.getHeaders("X-Cookie-User-Token").toList().singleOrNull() != userToken
        ) throw MediaFailure(403, "ACCESS_DENIED")
        return try {
            verify(userToken)
        } catch (error: MediaFailure) {
            if (error.status == 401) throw MediaFailure(403, "ACCESS_DENIED")
            throw error
        }
    }

    private fun bearer(request: HttpServletRequest): String = request.getHeaders("Authorization").toList()
        .singleOrNull()?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)
        ?: throw MediaFailure(401, "UNAUTHORIZED")

    private fun verify(raw: String): UUID = try {
        verifier.verify(raw)
    } catch (_: InvalidIdentityAccessToken) {
        throw MediaFailure(401, "INVALID_ACCESS_TOKEN")
    } catch (_: IdentityAuthenticationUnavailable) {
        throw MediaFailure(503, "AUTHENTICATION_UNAVAILABLE")
    }
}
