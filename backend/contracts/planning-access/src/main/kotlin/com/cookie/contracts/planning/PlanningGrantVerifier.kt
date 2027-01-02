package com.cookie.contracts.planning

import com.nimbusds.jose.*
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.jwk.*
import com.nimbusds.jwt.SignedJWT
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.*
import java.util.UUID

class GrantKeysUnavailable : RuntimeException()
class InvalidGrant : RuntimeException()

data class Assignment(
    val accountId: UUID, val jobId: UUID, val cycleId: UUID, val weekStart: LocalDate, val weekEnd: LocalDate,
) {
    init { require(weekStart.year in 1..9999 && weekEnd.year in 1..9999 && weekEnd == weekStart.plusDays(6)) }
}

data class PlanningGrant(
    val accountId: UUID, val grantId: UUID, val revision: Long, val periodId: UUID, val validUntil: Instant,
    val assignment: Assignment?,
)

/** Independent key set and issuer. Authorization is bound to the exact operation, job and account. */
class PlanningGrantVerifier(
    private val issuer: URI, private val audience: String, private val publicKeys: Path, private val clock: Clock,
) {
    init {
        require(issuer.scheme == "https" && issuer.host != null && issuer.rawUserInfo == null &&
            issuer.rawQuery == null && issuer.rawFragment == null)
        require(audience in setOf("meal_planner", "user", "recipe", "health"))
    }

    private fun keys(): List<ECKey> = try {
        val raw = Files.newInputStream(publicKeys).use { it.readNBytes(65537) }
        require(raw.size <= 65536)
        JWKSet.parse(raw.decodeToString()).keys.map { key ->
            require(key is ECKey && !key.isPrivate && !key.keyID.isNullOrBlank() && key.curve == Curve.P_256)
            require((key.keyUse == null || key.keyUse == KeyUse.SIGNATURE) &&
                (key.algorithm == null || key.algorithm == JWSAlgorithm.ES256))
            key
        }.also { require(it.size in 1..16 && it.distinctBy { key -> key.keyID }.size == it.size) }
    } catch (_: Exception) { throw GrantKeysUnavailable() }

    fun trustedKeys(): Set<java.security.interfaces.ECPublicKey> = try {
        keys().map { it.toECPublicKey() }.toSet()
    } catch (_: Exception) { throw GrantKeysUnavailable() }

    fun verify(
        token: String, scope: String, account: UUID, assignment: Assignment? = null, period: UUID? = null,
    ): PlanningGrant = try {
        require(token.length in 1..8192 && token.none { it.isISOControl() || it.isWhitespace() })
        val jwt = SignedJWT.parse(token)
        val header = jwt.header
        require(header.type == JOSEObjectType("planning-grant+jwt") && header.algorithm == JWSAlgorithm.ES256)
        require(header.criticalParams.isNullOrEmpty() && header.toJSONObject().keys.all { it in setOf("typ","alg","kid") })
        val key = keys().single { it.keyID == header.keyID }
        require(jwt.verify(ECDSAVerifier(key)))
        val c = jwt.jwtClaimsSet
        fun uuid(name: String) = c.getStringClaim(name).let { raw ->
            UUID.fromString(raw).also { require(it.variant() == 2 && it.toString() == raw) }
        }
        val now = clock.instant()
        require(c.issuer == issuer.toString() && c.audience == listOf(audience) && c.getStringClaim("azp") == "meal_planner")
        require(uuid("sub") == account && account.version() == 7)
        uuid("jti")
        val issued = c.issueTime.toInstant()
        val expires = c.expirationTime.toInstant()
        require(issued <= now && now < expires && Duration.between(issued, expires) <= Duration.ofMinutes(5))
        require(c.notBeforeTime?.toInstant()?.let { it <= now } != false)
        val revision = c.getClaim("grantRevision") as Long
        require(revision > 0 && c.getStringListClaim("scope") == listOf(scope))
        val periodId = uuid("subscriptionPeriodId")
        if (period != null) require(period == periodId)
        if (assignment == null) {
            require(scope == "user.planning.calendar" && audience == "user" && period != null)
            require(listOf("jobId","cycleId","weekStart","weekEnd").none { c.claims.containsKey(it) })
        } else {
            require(scope != "user.planning.calendar" && scope.startsWith("$audience."))
            require(assignment == Assignment(account, uuid("jobId"), uuid("cycleId"),
                LocalDate.parse(c.getStringClaim("weekStart")), LocalDate.parse(c.getStringClaim("weekEnd"))))
        }
        PlanningGrant(account, uuid("grantId"), revision, periodId, expires, assignment)
    } catch (e: GrantKeysUnavailable) {
        throw e
    } catch (_: Exception) { throw InvalidGrant() }
}
