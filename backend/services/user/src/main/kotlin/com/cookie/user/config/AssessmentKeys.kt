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
            health()
        }
    }

    fun receipt() = AssessmentWire.signingKeys(required(properties.healthReceiptKeys))
    fun health() = AssessmentWire.encryptionKeys(required(properties.healthEncryptionKeys), false)

    private fun required(path: String): String {
        if (path.isBlank()) throw AssessmentKeyUnavailable()
        return path
    }
}
