package com.zoffl.mybot.ui.settings

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

@Serializable
sealed interface SettingsDestination : NavKey {
    val title: String
    val parent: SettingsDestination?

    @Serializable
    data class Home(val id: String = "home") : SettingsDestination {
        override val title get() = "Settings"
        override val parent get() = null
    }

    @Serializable
    data class Providers(val id: String = "providers") : SettingsDestination {
        override val title get() = "Providers and models"
        override val parent get() = Home()
    }

    @Serializable
    data class DefaultModel(val id: String = "default-model") : SettingsDestination {
        override val title get() = "Default model"
        override val parent get() = Providers()
    }

    @Serializable
    data class Search(val id: String = "search") : SettingsDestination {
        override val title get() = "Web search"
        override val parent get() = Home()
    }

    @Serializable
    data class DeviceControl(val id: String = "device-control") : SettingsDestination {
        override val title get() = "Device control"
        override val parent get() = Home()
    }

    @Serializable
    data class ScreenCredential(val id: String = "screen-credential") : SettingsDestination {
        override val title get() = "Screen unlock"
        override val parent get() = Home()
    }

    @Serializable
    data class BackupConnection(val id: String = "backup-connection") : SettingsDestination {
        override val title get() = "Connection"
        override val parent get() = Home()
    }

    @Serializable
    data class AppInformation(val id: String = "app-information") : SettingsDestination {
        override val title get() = "App information"
        override val parent get() = Home()
    }
}
