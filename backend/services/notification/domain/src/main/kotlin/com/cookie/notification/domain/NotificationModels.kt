package com.cookie.notification.domain

import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID

enum class DevicePlatform { IOS, ANDROID }
enum class ReminderKind(val planning: Boolean = false) {
    FOOD, WATER, WEIGH, CALORIES_EXCEEDED, CALORIES_UNDER_TARGET,
    FIRST_PLAN_READY(true), NEXT_PLAN_READY(true), PLAN_GENERATION_FAILED(true)
}
class InvalidNotificationInput(message: String) : RuntimeException(message)
class NotificationAccountDeleted : RuntimeException("Account is deleted")
class NotificationDeviceNotFound : RuntimeException("Device not found")

data class NotificationSettings(
    val userId: UUID,
    val waterEnabled: Boolean = true,
    val foodEnabled: Boolean = true,
    val foodInactiveMinutes: Int = 240,
    val weighEnabled: Boolean = true,
    val weighTime: LocalTime = LocalTime.of(8, 0),
    val goalWarningEnabled: Boolean = true,
    val quietStart: LocalTime = LocalTime.of(23, 0),
    val quietEnd: LocalTime = LocalTime.of(8, 0),
    val timezone: String? = null,
    val locale: String = "ru",
    val schedulingStartedAt: Instant? = null,
    val mealPlannerEnabled: Boolean = true,
    val version: Long = 1,
) {
    fun apply(patch: SettingsPatch, now: Instant): NotificationSettings {
        patch.timezone?.let {
            if (it !in ZoneId.getAvailableZoneIds()) throw InvalidNotificationInput("timezone must be an IANA zone")
        }
        patch.foodInactiveMinutes?.let { if (it !in 1..10080) throw InvalidNotificationInput("food interval must be 1..10080 minutes") }
        patch.locale?.let { if (it !in setOf("ru", "en")) throw InvalidNotificationInput("locale must be ru or en") }
        return copy(
            version = version + 1,
            waterEnabled = patch.waterEnabled ?: waterEnabled,
            foodEnabled = patch.foodEnabled ?: foodEnabled,
            foodInactiveMinutes = patch.foodInactiveMinutes ?: foodInactiveMinutes,
            weighEnabled = patch.weighEnabled ?: weighEnabled,
            weighTime = patch.weighTime ?: weighTime,
            mealPlannerEnabled = patch.mealPlannerEnabled ?: mealPlannerEnabled,
            goalWarningEnabled = patch.goalWarningEnabled ?: goalWarningEnabled,
            quietStart = patch.quietStart ?: quietStart,
            quietEnd = patch.quietEnd ?: quietEnd,
            timezone = patch.timezone ?: timezone,
            locale = patch.locale ?: locale,
            schedulingStartedAt = schedulingStartedAt ?: if (patch.timezone != null) now else null,
        )
    }
}

class SettingsConflict(val current: NotificationSettings) : RuntimeException("Settings conflict")

data class SettingsCommand(val key: UUID, val expectedVersion: Long, val patch: SettingsPatch) {
    init {
        if (expectedVersion < 1 || patch == SettingsPatch()) throw InvalidNotificationInput("Invalid settings command")
    }
}

data class SettingsPatch(
    val waterEnabled: Boolean? = null,
    val foodEnabled: Boolean? = null,
    val foodInactiveMinutes: Int? = null,
    val weighEnabled: Boolean? = null,
    val weighTime: LocalTime? = null,
    val goalWarningEnabled: Boolean? = null,
    val mealPlannerEnabled: Boolean? = null,
    val quietStart: LocalTime? = null,
    val quietEnd: LocalTime? = null,
    val timezone: String? = null,
    val locale: String? = null,
)

data class PushDevice(val id: UUID, val userId: UUID, val platform: DevicePlatform, val deviceId: String, val token: String, val enabled: Boolean = true) {
    override fun toString() = "PushDevice(id=$id,platform=$platform,token=[redacted])"
}

// A literal URI path segment, excluding dot segments, percent escapes and matrix parameters.
private val ROUTABLE_DEVICE_ID = Regex("""^(?!\.{1,2}$)[A-Za-z0-9._~!$&'()*+,=:@-]{1,255}$""")

data class RegisterDevice(val platform: DevicePlatform, val deviceId: String, val token: String) {
    init {
        if (!ROUTABLE_DEVICE_ID.matches(deviceId) || token.isBlank() || token.length > 4096 || token.any { it.isISOControl() }) {
            throw InvalidNotificationInput("Invalid push device")
        }
    }
    override fun toString() = "RegisterDevice(platform=$platform,token=[redacted])"
}
data class DeviceRegistration(val device: PushDevice, val created: Boolean)
