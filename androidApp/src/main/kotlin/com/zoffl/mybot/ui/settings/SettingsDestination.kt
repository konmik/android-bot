package com.zoffl.mybot.ui.settings

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

@Serializable
sealed interface SettingsRoute : NavKey

@Serializable
sealed interface SettingsDestination : SettingsRoute {
    val title: String

    @Serializable
    data class Home(val id: String = "home") : SettingsDestination {
        override val title get() = "Settings"
    }

    @Serializable
    data class Providers(val id: String = "providers") : SettingsDestination {
        override val title get() = "Providers and models"
    }

    @Serializable
    data class DefaultModel(val id: String = "default-model") : SettingsDestination {
        override val title get() = "Default model"
    }

    @Serializable
    data class Search(val id: String = "search") : SettingsDestination {
        override val title get() = "Web search"
    }

    @Serializable
    data class SearchCatalogue(val id: String = "search-catalogue") : SettingsDestination {
        override val title get() = "Add search engine"
    }

    @Serializable
    data class SearchEditor(val engineId: String, val adding: Boolean) : SettingsDestination {
        override val title get() = if (adding) "Add search engine" else "Edit search engine"
    }

    @Serializable
    data class DeviceControl(val id: String = "device-control") : SettingsDestination {
        override val title get() = "Device control"
    }

    @Serializable
    data class ScreenCredential(val id: String = "screen-credential") : SettingsDestination {
        override val title get() = "Screen unlock"
    }

    @Serializable
    data class BackupConnection(val id: String = "backup-connection") : SettingsDestination {
        override val title get() = "Connection"
    }

    @Serializable
    data class AppInformation(val id: String = "app-information") : SettingsDestination {
        override val title get() = "App information"
    }
}

@Serializable
sealed interface ProviderRoute : SettingsRoute {
    @Serializable
    data object Selection : ProviderRoute

    @Serializable
    data class Editor(val provider: String, val method: String) : ProviderRoute

    @Serializable
    data class ProviderMethods(val provider: String) : ProviderRoute

    @Serializable
    data class Authentication(val provider: String, val method: String, val draftId: String? = null) : ProviderRoute

    @Serializable
    data class Setup(val provider: String, val method: String) : ProviderRoute
}
