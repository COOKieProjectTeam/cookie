package com.cookie.health.security

import com.cookie.health.HealthFailure
import com.cookie.health.config.HealthProperties
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.stereotype.Component
import com.cookie.contracts.assessment.AssessmentWire
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.util.Date
import java.util.UUID

@Component
class AssessmentReceipts(properties: HealthProperties, environment: Environment, private val mapper: ObjectMapper) {
    private val key = if (properties.receiptKeyPath.isBlank() && environment.acceptsProfiles(Profiles.of("dev", "test"))) {
        ECKeyGenerator(Curve.P_256).keyID("local-preview").generate()
    } else {
        val path = Path.of(properties.receiptKeyPath)
        require(Files.isRegularFile(path) && Files.size(path) in 1..16384) { "Invalid assessment signing key file" }
        ECKey.parse(Files.readString(path))
    }
    val publicKey get() = key.toPublicJWK()
    private val signer: ECDSASigner

    init {
        require(key.curve == Curve.P_256 && key.isPrivate && AssessmentWire.validKeyId(key.keyID))
        if (properties.receiptVerificationKeys.isNotBlank()) AssessmentWire.signingKeys(properties.receiptVerificationKeys)
        signer = ECDSASigner(key)
    }

    // A separate type and audience prevent a new proof entering the retired User protocol.
    private val proofType = JOSEObjectType("health-preview+jwt")

    fun proof(account: UUID, binding: String, now: Instant, expires: Instant): String {
        val claims = JWTClaimsSet.Builder().issuer("health").audience("health").subject(account.toString())
            .issueTime(Date.from(now)).expirationTime(Date.from(expires)).jwtID(UUID.randomUUID().toString())
            .claim("binding", binding).build()
        return SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES256).type(proofType).keyID(key.keyID).build(), claims)
            .apply { sign(signer) }.serialize()
    }

    fun verify(receipt: String, account: UUID, binding: String, now: Instant) {
        try {
            require(receipt.length in 1..AssessmentWire.MAX_RECEIPT_LENGTH)
            val jwt = SignedJWT.parse(receipt)
            require(jwt.header.algorithm == JWSAlgorithm.ES256 && jwt.header.type == proofType)
            require(jwt.header.keyID == key.keyID && jwt.header.criticalParams.isNullOrEmpty())
            require(jwt.verify(ECDSAVerifier(publicKey)))
            val claims = jwt.jwtClaimsSet
            require(claims.issuer == "health" && claims.audience == listOf("health") && claims.subject == account.toString())
            val issued = claims.issueTime.toInstant()
            val expires = claims.expirationTime.toInstant()
            require(issued <= now && now < expires && expires <= issued.plusSeconds(1800))
            require(claims.getStringClaim("binding") == binding)
        } catch (_: Exception) {
            throw HealthFailure("NEEDS_NEW_PREVIEW", 409)
        }
    }

    // Legacy delivery fixture. Never exposed by a new HTTP operation.
    internal fun issue(account: UUID, input: JsonNode, result: JsonNode, version: String, date: LocalDate,
              now: Instant, expires: Instant): String {
        val nonce = UUID.randomUUID()
        val claims = JWTClaimsSet.Builder()
            .issuer("health").audience("user-goal-acceptance").subject(account.toString()).jwtID(nonce.toString())
            .issueTime(Date.from(now)).expirationTime(Date.from(expires))
            .claim("purpose", input.path("purpose").asString())
            .claim("profileVersion", input.path("profileVersion").asLong())
            .claim("goalRevision", input.path("goalRevision").asLong())
            .claim("timezone", input.path("timezone").asString())
            .claim("assessmentDate", date.toString()).claim("policyVersion", version)
            .claim("inputHash", AssessmentWire.hash(mapper, input, nonce))
            .claim("resultHash", AssessmentWire.hash(mapper, result, nonce))
            .claim("assessmentJson", mapper.writeValueAsString(result))
        if (input.path("purpose").asString() == "INITIAL") {
            claims.claim("initialWeightHash", AssessmentWire.hash(mapper, AssessmentWire.weightInput(input), nonce))
        }
        val receipt = SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType(AssessmentWire.TYPE))
            .keyID(key.keyID).build(), claims.build()).apply { sign(signer) }.serialize()
        if (receipt.length > AssessmentWire.MAX_RECEIPT_LENGTH) throw HealthFailure("SERVICE_UNAVAILABLE", 503)
        return receipt
    }

}
