package com.cookie.contracts.planning

import com.nimbusds.jose.*
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.*
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.*
import java.util.Date
import java.util.UUID

class ScheduledPlanningGrantTest {
    private val now = Instant.parse("2026-12-13T10:00:00Z")
    private val user = UUID.fromString("019bc001-60a7-7101-b88f-53ad6d39545b")
    private val start = LocalDate.parse("2026-12-14")
    private val task = Assignment(user, UUID.randomUUID(), UUID.randomUUID(), start, start.plusDays(6))
    private val key = ECKeyGenerator(Curve.P_256).keyID("test").generate()
    private val period = UUID.randomUUID()
    private val issuer = URI("https://planning.example")
    private val scope = "user.planning.scheduled"

    private fun token(signer: ECKey = key, type: String = "planning-grant+jwt",
                      edit: JWTClaimsSet.Builder.() -> Unit = {}): String {
        val claims = JWTClaimsSet.Builder().subject(user.toString()).audience("user").issuer(issuer.toString())
            .jwtID(UUID.randomUUID().toString()).issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(300)))
            .claim("azp", "meal_planner").claim("scope", listOf(scope))
            .claim("grantId", UUID.randomUUID().toString()).claim("grantRevision", 4L)
            .claim("jobId", task.jobId.toString()).claim("cycleId", task.cycleId.toString())
            .claim("weekStart", start.toString()).claim("weekEnd", task.weekEnd.toString())
            .claim("subscriptionPeriodId", period.toString()).apply(edit).build()
        return SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES256).keyID("test").type(JOSEObjectType(type)).build(), claims)
            .also { it.sign(ECDSASigner(signer)) }.serialize()
    }

    @Test fun exactAccountWindowAudienceAndTrustDomain(@TempDir dir: Path) {
        val file = Files.writeString(dir.resolve("jwks"), JWKSet(key.toPublicJWK()).toString())
        val verifier = PlanningGrantVerifier(issuer, "user", file, Clock.fixed(now, ZoneOffset.UTC))
        val valid = token()
        assertEquals(4L, verifier.verify(valid, scope, user, task, period).revision)
        for (invalid in listOf(
            token(type = "workload+jwt"), token(ECKeyGenerator(Curve.P_256).generate()),
            token { issuer("https://identity.example") }, token { audience("recipe") },
            token { expirationTime(Date.from(now.plusSeconds(301))) }, token { expirationTime(Date.from(now)) },
            token { issueTime(Date.from(now.plusSeconds(1))) }, token { claim("azp", "recipe") },
            token { claim("grantRevision", 0) }, token { claim("grantRevision", 2.5) },
            token { claim("scope", listOf("user.planning.calendar")) },
            token { subject(UUID.randomUUID().toString()) }, token { claim("weekEnd", start.toString()) },
            token { claim("cycleId", UUID.randomUUID().toString()) }, token { claim("jobId", UUID.randomUUID().toString()) },
        )) assertThrows<InvalidGrant> { verifier.verify(invalid, scope, user, task, period) }
        assertThrows<InvalidGrant> { verifier.verify(valid, scope, user, task, UUID.randomUUID()) }
        Files.writeString(file, JWKSet(key).toString(false))
        assertThrows<GrantKeysUnavailable> { verifier.verify(valid, scope, user, task) }
    }
}
