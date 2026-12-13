package com.cookie.food_catalog

import com.cookie.food_catalog.configuration.FoodCatalogConfiguration
import com.cookie.food_catalog.configuration.FoodCatalogProperties
import com.cookie.food_catalog.security.IdentityTokens
import com.nimbusds.jose.*
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.*
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.assertj.core.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import java.time.*
import java.util.Date

class FoodCatalogAuthenticationTest {
    private val origin = "https://identity.invalid"
    private val user = "01900000-0000-7000-8000-000000000001"
    private val initial = Instant.parse("2026-01-01T10:00:00Z")
    private var now = initial
    private val clock = object : Clock() {
        override fun instant() = now
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: ZoneId) = Clock.fixed(now,zone)
    }
    private fun key(id: String) = ECKeyGenerator(Curve.P_256).keyID(id)
        .keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.ES256).generate()
    private fun token(key: ECKey, type: String = "at+jwt", issuer: String = origin, sub: String = user,
                      audiences: List<String> = listOf("cookie"), embedded: Boolean = false): String {
        val header = JWSHeader.Builder(JWSAlgorithm.ES256).keyID(key.keyID).type(JOSEObjectType(type))
        if (embedded) header.jwk(key.toPublicJWK())
        val claims = JWTClaimsSet.Builder().subject(sub).issuer(issuer).audience(audiences)
            .claim("sid",user).jwtID(user).issueTime(Date.from(initial))
            .expirationTime(Date.from(initial.plusSeconds(3600))).build()
        return SignedJWT(header.build(), claims).apply { sign(ECDSASigner(key)) }.serialize()
    }

    @Test fun rotationAndFailedRefreshKeepTheOriginalTrustDeadline() {
        val retiring = key("old")
        val active = key("new")
        var keys: String? = JWKSet(retiring.toPublicJWK()).toString()
        var attempts = 0
        val tokens = IdentityTokens({ attempts++; requireNotNull(keys) }, origin, "cookie", clock)
        assertThat(tokens.verify(token(retiring)).toString()).isEqualTo(user)
        assertThatThrownBy { tokens.verify(token(active)) }.hasMessage("INVALID_ACCESS_TOKEN")
        assertThat(attempts).isOne()
        keys = JWKSet(listOf(retiring.toPublicJWK(),active.toPublicJWK())).toString()
        now = initial.plusSeconds(30)
        assertThat(tokens.verify(token(active))).isEqualTo(tokens.verify(token(retiring)))
        keys = null
        now = initial.plusSeconds(329)
        tokens.refresh()
        assertThat(tokens.verify(token(active)).toString()).isEqualTo(user)
        now = initial.plusSeconds(330)
        assertThat(tokens.ready()).isFalse()
        assertThatThrownBy { tokens.verify(token(active)) }.hasMessage("AUTHENTICATION_UNAVAILABLE")
        assertThat(attempts).isEqualTo(3)
    }

    @Test fun untrustedClaimsAndHeadersCannotSelectAnAccount() {
        val signed = key("active")
        val tokens = IdentityTokens({ JWKSet(signed.toPublicJWK()).toString() }, origin, "cookie", clock)
        listOf(token(key("active")), token(signed,type="JWT"), token(signed,embedded=true),
            token(signed,issuer="https://other.invalid"),token(signed,audiences=listOf("cookie","other")),
            token(signed,sub=user.replace("-7000-","-4000-")),token(signed)+" ", "a".repeat(8193)).forEach {
            assertThatThrownBy { tokens.verify(it) }.hasMessage("INVALID_ACCESS_TOKEN")
        }
    }

    @Test fun staleDeletionPositionRequiresNewOperatorVerification() {
        fun start() = com.cookie.food_catalog.infrastructure.messaging.DeletionCheckpoint(initial, initial, 10)
        assertThat(start().observe(initial.plusSeconds(300),initial,10)).isFalse()
        assertThat(start().observe(initial,initial,9)).isFalse()
        val running = start()
        assertThat(running.observe(initial.plusSeconds(120),initial,15)).isTrue()
        assertThat(running.observe(initial.plusSeconds(240),initial,14)).isFalse()
        assertThat(running.observe(initial.plusSeconds(241),initial,15)).isFalse()
        val replaced = start()
        assertThat(replaced.observe(initial.plusSeconds(1),initial.plusSeconds(1),15)).isFalse()
        assertThat(replaced.observe(initial.plusSeconds(2),initial,15)).isFalse()
        val disconnected = start()
        assertThat(disconnected.observe(initial.plusSeconds(1),initial,15)).isTrue()
        assertThat(disconnected.observe(initial.plusSeconds(301),initial,16)).isFalse()
    }

    @Test fun productionRejectsUnexpectedOriginsBeforeNetworkAccess() {
        val env = MockEnvironment().withProperty("spring.datasource.username","food_catalog_runtime")
            .withProperty("spring.datasource.password","fixture")
            .withProperty("spring.datasource.url","jdbc:postgresql://db.invalid/food_catalog?sslmode=verify-full")
            .withProperty("spring.data.redis.url","rediss://user:fixture@cache.invalid")
        val settings = FoodCatalogProperties().apply {
            hmac = "x".repeat(32)
            contact = "test@example.invalid"
            egress = "test"
            durableCreatedAt = initial.toString()
            durableVerifiedAt = initial.toString()
            durableAckFloor = 0
        }
        fun rejected() {
            assertThatThrownBy { FoodCatalogConfiguration().tokens(settings,env,clock) }
                .isInstanceOf(IllegalArgumentException::class.java)
        }
        for (url in listOf("http://identity.invalid/v1/auth/jwks","$origin/keys","$origin/v1/auth/jwks?q=1",
            "https://foo@identity.invalid/v1/auth/jwks","$origin/v1/auth/jwks#key")) {
            settings.jwksUrl = url
            rejected()
        }
        settings.jwksUrl = "$origin/v1/auth/jwks"
        settings.provisionLocalBroker = true
        rejected()
        settings.provisionLocalBroker = false
        env.setProperty("spring.data.redis.url","redis://cache.invalid")
        rejected()
        env.setProperty("spring.data.redis.url","rediss://user:fixture@cache.invalid")
        env.setProperty("spring.datasource.url","jdbc:postgresql://db.invalid/food_catalog?sslmode=require")
        rejected()
    }
}
