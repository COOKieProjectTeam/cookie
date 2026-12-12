package com.cookie.user.config

import com.cookie.contracts.assessment.AssessmentWire
import com.cookie.contracts.assessment.AssessmentKeyUnavailable
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.stereotype.Component

@Component
class AssessmentKeys(private val properties: UserProperties, environment: Environment) {
    init {
        if (!environment.acceptsProfiles(Profiles.of("dev", "test"))) {
            receipt()
            recipients()
        }
    }

    fun receipt() = AssessmentWire.signingKeys(required(properties.healthReceiptKeys))
    fun recipients() = AssessmentWire.recipientKeys(required(properties.assessmentDecryptionKeys), required(properties.healthEncryptionKeys))
    fun own() = AssessmentWire.encryptionKeys(required(properties.assessmentDecryptionKeys), true)

    private fun required(path: String): String {
        if (path.isBlank()) throw AssessmentKeyUnavailable()
        return path
    }
}
