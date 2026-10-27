package com.zoffl.mybot.ui

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

@Serializable
sealed interface Destination : NavKey {
    @Serializable
    data class Main(val id: String = "main") : Destination

    @Serializable
    data class NewProject(val id: String = "new-project") : Destination

    @Serializable
    data class Chat(val projectId: String? = null) : Destination

    @Serializable
    data class AdbSetup(val id: String = "adb-setup") : Destination

    @Serializable
    data class Settings(val page: com.zoffl.mybot.ui.settings.SettingsDestination = com.zoffl.mybot.ui.settings.SettingsDestination.Home()) : Destination
}
