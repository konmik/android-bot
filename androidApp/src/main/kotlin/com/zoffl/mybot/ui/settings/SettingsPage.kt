package com.zoffl.mybot.ui.settings

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

@Serializable
sealed interface SettingsPage : NavKey {
    val title: String
    val parent: SettingsPage?

    @Serializable
    data object Home : SettingsPage {
        override val title get() = "Settings"
        override val parent get() = null
    }

    @Serializable
    data object Providers : SettingsPage {
        override val title get() = "Providers and models"
        override val parent get() = Home
    }

    @Serializable
    data object DefaultModel : SettingsPage {
        override val title get() = "Default model"
        override val parent get() = Providers
    }

    @Serializable
    data object DeviceControl : SettingsPage {
        override val title get() = "Device control"
        override val parent get() = Home
    }

    @Serializable
    data object ScreenCredential : SettingsPage {
        override val title get() = "Screen unlock"
        override val parent get() = Home
    }

    @Serializable
    data object BackupConnection : SettingsPage {
        override val title get() = "Connection"
        override val parent get() = Home
    }

    @Serializable
    data object AppInformation : SettingsPage {
        override val title get() = "App information"
        override val parent get() = Home
    }
}
