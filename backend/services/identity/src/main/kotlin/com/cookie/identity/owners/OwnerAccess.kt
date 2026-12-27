package com.cookie.identity.owners

import com.cookie.identity.config.IdentityProperties
import com.cookie.identity.security.TotpAuthenticatorSecrets
import com.cookie.platform.web.security.InvalidWorkloadToken
import com.cookie.platform.web.security.WorkloadKeysUnavailable
import com.cookie.platform.web.security.WorkloadTokenVerifier
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component
import java.net.URI
import java.nio.file.Path
import java.security.SecureRandom
import java.time.Clock
import java.time.Instant

internal class OwnerAccessDenied : RuntimeException()
internal class OwnerKeysUnavailable : RuntimeException()

/** Only the dedicated admin instance can reach this controller. Fail closed if unconfigured. */
@Component
internal class OwnerAccess(
    environment: Environment,
    properties: IdentityProperties,
    random: SecureRandom,
    clock: Clock,
) {
    private val verifier: WorkloadTokenVerifier?
    final val factors: TotpAuthenticatorSecrets

    init {
        val issuer = environment.getProperty("cookie.identity.owner-workload-issuer", "")
        val path = environment.getProperty("cookie.identity.owner-workload-jwks-path", "")
        val key = environment.getProperty("cookie.identity.owner-factor-key", "")
        val settings = listOf(issuer, path, key)
        require(settings.all(String::isEmpty) || settings.none(String::isBlank)) {
            "Configure the owner issuer, verification keys and a separate factor key together"
        }
        require(key.isEmpty() || key != environment.getProperty("cookie.identity.two-factor-key")) {
            "Owners must have an independent second-factor key"
        }
        factors = TotpAuthenticatorSecrets(random, key, properties.rateLimitHmacKey, local = false)
        verifier = if (issuer.isEmpty()) null else
            WorkloadTokenVerifier(URI.create(issuer), "identity", Path.of(path), clock)
    }

    fun authorize(request: HttpServletRequest): Instant {
        val authorization = request.getHeaders("Authorization").toList().singleOrNull() ?: deny()
        if (!authorization.startsWith("Bearer ", true) ||
            request.getHeader("X-Cookie-User-Token") != null || request.getHeader("X-User-Id") != null ||
            request.queryString != null
        ) deny()
        val principal = try {
            (verifier ?: deny()).authenticate(authorization.substring(7))
        } catch (_: InvalidWorkloadToken) {
            deny()
        } catch (_: WorkloadKeysUnavailable) {
            throw OwnerKeysUnavailable()
        }
        if (principal.subject != "web_bff_admin") deny()
        return principal.validUntil
    }

    private fun deny(): Nothing {
        LoggerFactory.getLogger(OwnerAccess::class.java).warn("Owner operation denied: workload not authorized")
        throw OwnerAccessDenied()
    }
}
