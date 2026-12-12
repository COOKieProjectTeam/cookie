package com.cookie.notification.domain

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class RegisterDeviceTest {
    @Test
    fun `device ID must round trip as a single literal path segment`() {
        for (id in listOf("mobile/02", "mobile\\02", ".", "..", "a;param", "phone#1", "x?y", "%2F", "a\nb", "", "a".repeat(256))) {
            assertThatThrownBy { RegisterDevice(DevicePlatform.ANDROID, id, "token") }
                .describedAs("device ID %s", id)
                .isInstanceOf(InvalidNotificationInput::class.java)
        }
        for (id in listOf("A", "ios:Phone_1-A.~+", "a".repeat(255))) {
            assertThat(RegisterDevice(DevicePlatform.IOS, id, "token").deviceId).isEqualTo(id)
        }
    }

    @ParameterizedTest
    @EnumSource(DevicePlatform::class)
    fun `FCM token identity preserves opaque bytes and letter case on both platforms`(platform: DevicePlatform) {
        val opaque = "AB12".repeat(16)
        assertThat(RegisterDevice(platform, "phone", opaque).token).isEqualTo(opaque)
        assertThat(RegisterDevice(platform, "phone", opaque.lowercase()).token).isNotEqualTo(opaque)
    }
}
