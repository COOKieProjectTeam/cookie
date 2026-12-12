package com.cookie.user

import com.cookie.contracts.assessment.AssessmentKeyUnavailable
import com.cookie.user.config.AssessmentKeys
import com.cookie.user.config.UserProperties
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.mock.env.MockEnvironment
import java.nio.file.Files
import java.nio.file.Path

class AssessmentMessagingTest {
    @Test
    fun neverAddressHealthCommandsToUserEvenUnderAnotherKeyId(@TempDir dir: Path) {
        fun save(name: String, data: String) = Files.writeString(dir.resolve(name), data).toString()
        val receipt = ECKeyGenerator(Curve.P_256).keyID("receipt").generate()
        val user = RSAKeyGenerator(2048).keyID("user").generate()
        val alias = RSAKey.Builder(user.toPublicJWK()).keyID("health").build()
        val properties = UserProperties().apply {
            healthReceiptKeys = save("verify", JWKSet(receipt.toPublicJWK()).toString())
            healthEncryptionKeys = save("health", JWKSet(alias).toString())
            assessmentDecryptionKeys = save("own", JWKSet(user).toString(false))
        }
        assertThatThrownBy { AssessmentKeys(properties, MockEnvironment()) }.isInstanceOf(AssessmentKeyUnavailable::class.java)
    }
}
