package com.cookie.web_bff.session

import com.cookie.identity.client.generated.api.OwnersApi
import com.cookie.identity.client.generated.infrastructure.RequestConfig
import com.cookie.identity.client.generated.infrastructure.RequestMethod
import com.cookie.identity.client.generated.model.*
import com.cookie.platform.web.BoundedHttpExchange
import com.cookie.web_bff.generated.browser.model.BrowserActivationSetup
import com.cookie.web_bff.generated.browser.model.BrowserActivationStart
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Lazy
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.Date
import java.util.UUID

/** Loaded only by a live admin instance. The site has neither this provider nor a workload key. */
@Lazy
@Component
@ConditionalOnProperty(name = ["web-bff.realm"], havingValue = "admin")
internal class IdentityOwners(env: Environment, private val mapper: ObjectMapper) : OwnerSessions {
    private val source = serviceOrigin(env, "identity")
    private val issuer = env.getRequiredProperty("web-bff.workload-issuer").also {
        val uri = URI(it)
        require(uri.scheme == "https" && uri.host != null && uri.userInfo == null &&
            uri.rawQuery == null && uri.rawFragment == null)
    }
    private val key = ECKey.parse(Files.readString(Path.of(env.getRequiredProperty("web-bff.workload-key"))))
        .also { require(it.isPrivate && it.curve == Curve.P_256 && !it.keyID.isNullOrBlank()) }
    private val proxy = env.getProperty("web-bff.trusted-proxy", "").trim()
    private val timeout = Duration.ofSeconds(5)
    private val http = BoundedHttpExchange(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
        .followRedirects(HttpClient.Redirect.NEVER).build())
    private val api = OwnersApi(RestClient.builder().baseUrl(source.toString()).build())

    private fun workload(): String {
        val now = Instant.now()
        val claims = JWTClaimsSet.Builder().subject("web_bff_admin").issuer(issuer).audience("identity")
            .issueTime(Date.from(now.minusSeconds(1))).expirationTime(Date.from(now.plusSeconds(60)))
            .jwtID(UUID.randomUUID().toString()).build()
        val header = JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType("workload+jwt")).keyID(key.keyID).build()
        return SignedJWT(header, claims).also { it.sign(ECDSASigner(key)) }.serialize()
    }

    // Use the generated client's operation definitions with the same bounded transport as site calls.
    private inline fun <reified T : Any> send(config: RequestConfig<*>): T {
        val response = try {
            require(config.method == RequestMethod.POST && config.requiresAuthentication &&
                config.path.startsWith("/internal/v1/owners/") && config.params.isEmpty() && config.query.isEmpty())
            val request = HttpRequest.newBuilder(source.resolve(config.path)).timeout(timeout)
                .header("Content-Type", "application/json").header("Accept", "application/json")
                .header("Authorization", "Bearer " + workload())
                .apply { clientAddress(proxy)?.let { header("X-Forwarded-For", it) } }
                .POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(config.body))).build()
            http.send(request, timeout, 8192)
        } catch (_: Exception) { throw SessionUnavailable() }
        val delay = response.headers().firstValue("Retry-After").orElse("").toLongOrNull()?.coerceIn(1, 2147483647)
        when (response.statusCode()) {
            400 -> throw invalid()
            401 -> throw LoginDenied()
            429 -> throw ApiFailure(429, "RATE_LIMITED", delay ?: 1)
            204 -> if (T::class == Unit::class) return Unit as T else throw SessionUnavailable()
            200 -> if (T::class == Unit::class) throw SessionUnavailable()
            else -> throw SessionUnavailable(delay ?: 2)
        }
        return try { mapper.readValue(response.body(), T::class.java) } catch (_: Exception) { throw SessionUnavailable() }
    }

    override fun start(input: BrowserActivationStart): OwnerSessions.Start {
        val result = send<OwnerActivation>(api.startOwnerActivationRequestConfig(OwnerActivationStart(input.secret, input.password)))
        return OwnerSessions.Start(result.activationId, BrowserActivationSetup(result.totpUri, result.expiresAt))
    }

    override fun confirm(id: UUID, code: String) {
        send<Unit>(api.confirmOwnerActivationRequestConfig(OwnerActivationProof(id, code)))
    }

    override fun signIn(name: String, password: String, factor: String?): Credentials {
        val result = send<OwnerLoginResult>(api.loginOwnerRequestConfig(OwnerLogin(name, password, factor ?: throw invalid())))
        val seconds = Duration.between(Instant.now(), result.expiresAt.toInstant()).seconds
        if (seconds <= 0 || result.sessionToken.isBlank()) throw SessionUnavailable()
        // The second encrypted slot is used solely for durable logout. Owner sessions never rotate.
        return Credentials(result.sessionToken, result.sessionToken, seconds, seconds, result.ownerId, UUID.randomUUID())
    }

    override fun active(session: AuthorizedSession): Boolean = try {
        val result = send<OwnerSession>(api.checkOwnerSessionRequestConfig(OwnerSessionProof(session.token)))
        result.ownerId == session.account && result.expiresAt.toInstant().isAfter(Instant.now())
    } catch (_: LoginDenied) { false } catch (e: ApiFailure) { throw SessionUnavailable(e.delay ?: 2) }

    override fun refresh(token: String, key: UUID): Credentials = throw LoginDenied()

    override fun logout(token: String) {
        try {
            send<Unit>(api.logoutOwnerRequestConfig(OwnerSessionProof(token)))
        } catch (e: ApiFailure) { throw SessionUnavailable(e.delay ?: 2) }
    }
}
