package com.cookie.notification.persistence

import com.cookie.notification.domain.SettingsCommand
import com.cookie.notification.domain.SettingsPatch
import java.util.UUID

/** Submit a fresh user action against the current fixture state. */
internal fun JdbcNotificationRepository.changeSettings(user: UUID, patch: SettingsPatch) =
    updateSettings(user, SettingsCommand(UUID.randomUUID(), settings(user).version, patch))
