package com.zoffl.mybot.ui

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

@Serializable
sealed interface Destination : NavKey {
    @Serializable
    class Main : Destination {
        override fun equals(other: Any?) = other is Main
        override fun hashCode() = 0
    }

    @Serializable
    data class Chat(val projectId: String? = null) : Destination

    @Serializable
    data object AdbSetup : Destination

    @Serializable
    data class Settings(val page: com.zoffl.mybot.ui.settings.SettingsDestination = com.zoffl.mybot.ui.settings.SettingsDestination.Home) : Destination
}
