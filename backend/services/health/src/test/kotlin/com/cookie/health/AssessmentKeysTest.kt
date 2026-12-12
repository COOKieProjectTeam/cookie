package com.cookie.health

import com.cookie.contracts.assessment.AssessmentKeyUnavailable
import com.cookie.contracts.assessment.AssessmentWire
import com.cookie.health.config.HealthProperties
import com.cookie.health.domain.AssessmentPolicy
import com.cookie.health.messaging.HealthAssessmentExecution
import com.cookie.health.persistence.HealthDatabase
import com.cookie.health.persistence.HealthMeasurements
import com.cookie.health.security.AssessmentReceipts
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.SignedJWT
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.mock.env.MockEnvironment
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class AssessmentKeysTest {
    @TempDir lateinit var directory: Path
    private val env = MockEnvironment()
    private val mapper = JsonMapper.builder().build()
    private val account = UUID.randomUUID()
    private val now = Instant.parse("2026-11-18T12:00:00Z")
    private val signer = ECKeyGenerator(Curve.P_256).keyID("signer").generate()
    private val keys = listOf(signer.toPublicJWK())
    private val properties by lazy {
        HealthProperties().apply {
            receiptKeyPath = file("signer.jwk", signer.toJSONString())
            receiptVerificationKeys = file("verification.jwks", JWKSet(keys).toString())
        }
    }

    private fun file(name: String, data: String) = Files.writeString(directory.resolve(name), data).toString()

    private fun receipt() = AssessmentReceipts(properties, env, mapper).issue(
        account, mapper.readTree("""{"purpose":"INITIAL","profileVersion":1,"goalRevision":0,"timezone":"UTC"}"""),
        mapper.createObjectNode(), AssessmentPolicy.VERSION, now.atZone(ZoneOffset.UTC).toLocalDate(), now, now.plusSeconds(1800),
    )

    @Test
    fun receiptBindsAccountSignatureAndExclusiveExpiry() {
        val token = receipt()
        assertThat(AssessmentWire.claims(token, keys, account, now.plusSeconds(1799)).subject).isEqualTo(account.toString())
        assertThatThrownBy { AssessmentWire.claims(token, keys, account, now.plusSeconds(1800)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { AssessmentWire.claims(token, keys, UUID.randomUUID(), now) }
            .isInstanceOf(IllegalArgumentException::class.java)
        val index = token.lastIndexOf('.') + 1
        val changed = token.replaceRange(index, index + 1, if (token[index] == 'A') "B" else "A")
        assertThatThrownBy { AssessmentWire.claims(changed, keys, account, now) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun receiptDistinguishesMalformedKeyIdsFromUnavailableKeys() {
        val claims = SignedJWT.parse(receipt()).jwtClaimsSet
        fun verify(kid: String?) {
            val header = JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType(AssessmentWire.TYPE)).keyID(kid).build()
            val token = SignedJWT(header, claims).apply { sign(ECDSASigner(signer)) }.serialize()
            AssessmentWire.claims(token, keys, account, now)
        }
        assertThatThrownBy { verify("new") }.isInstanceOf(AssessmentKeyUnavailable::class.java)
        for (kid in listOf(null, "", " ")) {
            assertThatThrownBy { verify(kid) }.isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Test
    fun ciphertextDistinguishesMalformedKeyIdsFromUnavailableKeys() {
        val key = RSAKeyGenerator(2048).keyID("health").generate()
        fun encrypted(kid: String?) = AssessmentWire.encrypt(
            RSAKey.Builder(key.toPublicJWK()).keyID(kid).build(), mapper.createObjectNode(),
        )
        assertThatThrownBy { AssessmentWire.decrypt(listOf(key), encrypted("new"), mapper) }
            .isInstanceOf(AssessmentKeyUnavailable::class.java)
        for (kid in listOf(null, "", " ")) {
            val message = encrypted(kid)
            assertThatThrownBy { AssessmentWire.decrypt(listOf(key), message, mapper) }
                .isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Test
    fun verificationSetMustContainActualSigningPoint() {
        val other = ECKeyGenerator(Curve.P_256).keyID(signer.keyID).generate()
        properties.receiptVerificationKeys = file("other.jwks", JWKSet(other.toPublicJWK()).toString())
        assertThatThrownBy { AssessmentReceipts(properties, env, mapper) }
            .isInstanceOfAny(IllegalArgumentException::class.java, AssessmentKeyUnavailable::class.java)
    }

    @Test
    fun signingKeyMustActuallySignForItsPublicPoint() {
        val invalid = signer.toJSONObject().apply { put("d", ECKeyGenerator(Curve.P_256).generate().d.toString()) }
        properties.receiptKeyPath = file("invalid", mapper.writeValueAsString(invalid))
        assertThatThrownBy { AssessmentReceipts(properties, env, mapper) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun rejectSigningKeyThatCannotFitAReceipt() {
        val huge = ECKeyGenerator(Curve.P_256).keyID("a".repeat(8192)).generate()
        properties.receiptKeyPath = file("large", huge.toJSONString())
        properties.receiptVerificationKeys = file("verify-large", JWKSet(huge.toPublicJWK()).toString())
        assertThatThrownBy { AssessmentReceipts(properties, env, mapper) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun rejectEncryptionKeyThatCannotFitAnEvent() {
        val key = RSAKeyGenerator(2048).keyID("a".repeat(50000)).generate()
        val path = file("oversize.jwks", JWKSet(key.toPublicJWK()).toString())
        assertThat(Files.size(Path.of(path))).isLessThan(65536)
        assertThatThrownBy { AssessmentWire.encryptionKeys(path, false) }.isInstanceOf(AssessmentKeyUnavailable::class.java)
    }

    @Test
    fun rejectLocalEncryptionWithOversizedKeyIdBeforePersistingInput() {
        val key = RSAKeyGenerator(2048).keyID("a".repeat(50000)).generate()
        val path = file("retained.jwks", JWKSet(key).toString(false))
        val retained = AssessmentWire.encryptionKeys(path, true).single()
        assertThatThrownBy { AssessmentWire.encrypt(retained.toPublicJWK(), mapper.createObjectNode()) }
            .isInstanceOf(AssessmentKeyUnavailable::class.java)
    }

    @Test
    fun separateRecipientLabelsCannotReuseTheSameRsaKey() {
        val key = RSAKeyGenerator(2048).keyID("health").generate()
        val padded = com.nimbusds.jose.util.Base64URL.encode(byteArrayOf(0) + key.modulus.decode())
        val alias = RSAKey.Builder(padded, key.publicExponent).keyID("user").build()
        properties.assessmentDecryptionKeys = file("health.jwks", JWKSet(key).toString(false))
        properties.userEncryptionKeys = file("user.jwks", JWKSet(alias).toString())
        val source = DriverManagerDataSource()
        val db = HealthDatabase(JdbcTemplate(source), TransactionTemplate(DataSourceTransactionManager(source)))
        val store = HealthMeasurements(db, mapper, Clock.fixed(now, ZoneOffset.UTC))
        val receipts = AssessmentReceipts(properties, env, mapper)
        assertThatThrownBy { HealthAssessmentExecution(store, receipts, properties, mapper, env) }
            .isInstanceOfAny(IllegalArgumentException::class.java, AssessmentKeyUnavailable::class.java)
    }
}
