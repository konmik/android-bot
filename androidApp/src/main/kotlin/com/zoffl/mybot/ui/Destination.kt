package com.zoffl.mybot.ui

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

@Serializable
sealed interface Destination : NavKey {
    @Serializable
    data object Main : Destination

    @Serializable
    data class Chat(val projectId: String? = null) : Destination

    @Serializable
    data class Settings(val page: com.zoffl.mybot.ui.settings.SettingsPage = com.zoffl.mybot.ui.settings.SettingsPage.Home) : Destination
}
