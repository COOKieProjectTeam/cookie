package com.cookie.planning.fixture

import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jwt.SignedJWT
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.json.JsonMapper
import java.nio.file.*
import java.time.*
import java.util.UUID

class FixtureTest {
    @Test fun revisionRenewalAndWithdrawal(@TempDir dir: Path) {
        val now = Instant.parse("2026-12-13T10:00:00Z")
        val key = ECKeyGenerator(Curve.P_256).keyID("issuer").generate()
        val account = UUID.randomUUID()
        val path = dir.resolve("periods.json")
        val mapper = JsonMapper.builder().build()
        fun write(active: Boolean, revision: Long) {
            Files.write(path, mapper.writeValueAsBytes(listOf(mapOf("active" to active, "revision" to revision,
                "accountId" to account, "subscriptionPeriodId" to UUID.randomUUID(), "validFrom" to now.toString(),
                "validUntil" to now.plusSeconds(75).toString()))))
        }
        val fixture = Fixture(path, key, Clock.fixed(now, ZoneOffset.UTC))
        fun issue(revision: Long) = fixture.issue(mapper.readTree(
            """{"scope":"user.planning.calendar","revision":$revision,"accountId":"$account"}"""))
        write(true, 1)
        assertEquals(now.plusSeconds(75), SignedJWT.parse(issue(1)).jwtClaimsSet.expirationTime.toInstant())
        write(true, 2)
        assertThrows<IllegalArgumentException> { issue(1) }
        issue(2)
        write(false, 3)
        assertThrows<IllegalArgumentException> { issue(3) }
    }
}
