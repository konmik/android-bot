package com.zoffl.android.bot.ui

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable
import com.zoffl.android.bot.ui.settings.SettingsDestination

@Serializable
sealed interface Destination : NavKey {
    @Serializable
    data class Main(val id: String = "main") : Destination

    @Serializable
    data class NewProject(val id: String = "new-project") : Destination

    @Serializable
    data class ProjectDetails(val projectFolder: String) : Destination

    @Serializable
    data class Chat(val projectFolder: String? = null) : Destination

    @Serializable
    data class AdbSetup(val id: String = "adb-setup") : Destination

    @Serializable
    data class Settings(val page: SettingsDestination = SettingsDestination.Home()) : Destination
}
