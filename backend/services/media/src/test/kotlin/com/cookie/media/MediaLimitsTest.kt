package com.cookie.media

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.runner.ApplicationContextRunner

class MediaLimitsTest {
    @EnableConfigurationProperties(MediaLimits::class)
    private class LimitConfiguration

    @Test fun configuredCapacityOverridesAreApplied() {
        ApplicationContextRunner().withUserConfiguration(LimitConfiguration::class.java)
            .withPropertyValues("cookie.media.limits.active-uploads=2", "cookie.media.limits.project-bytes=3456789")
            .run { context ->
                val limits = context.getBean(MediaLimits::class.java)
                assertEquals(2, limits.activeUploads)
                assertEquals(3_456_789L, limits.projectBytes)
            }
    }
}
