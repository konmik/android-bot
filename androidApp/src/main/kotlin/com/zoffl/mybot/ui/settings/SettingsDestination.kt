package com.zoffl.mybot.ui.settings

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

@Serializable
sealed interface SettingsRoute : NavKey

@Serializable
sealed interface SettingsDestination : SettingsRoute {
    @Serializable
    data class Home(val id: String = "home") : SettingsDestination

    @Serializable
    data class Providers(val id: String = "providers") : SettingsDestination

    @Serializable
    data class DefaultModel(val id: String = "default-model") : SettingsDestination

    @Serializable
    data class Search(val id: String = "search") : SettingsDestination

    @Serializable
    data class SearchCatalogue(val id: String = "search-catalogue") : SettingsDestination

    @Serializable
    data class SearchEditor(val engineId: String, val adding: Boolean) : SettingsDestination

    @Serializable
    data class DeviceControl(val id: String = "device-control") : SettingsDestination

    @Serializable
    data class ScreenCredential(val id: String = "screen-credential") : SettingsDestination

    @Serializable
    data class BackupConnection(val id: String = "backup-connection") : SettingsDestination

    @Serializable
    data class AppInformation(val id: String = "app-information") : SettingsDestination
}

val SettingsDestination.title: String
    get() = when (this) {
        is SettingsDestination.Home -> "Settings"
        is SettingsDestination.Providers -> "Providers and models"
        is SettingsDestination.DefaultModel -> "Default model"
        is SettingsDestination.Search -> "Web search"
        is SettingsDestination.SearchCatalogue -> "Add search engine"
        is SettingsDestination.SearchEditor -> if (adding) "Add search engine" else "Edit search engine"
        is SettingsDestination.DeviceControl -> "Device control"
        is SettingsDestination.ScreenCredential -> "Screen unlock"
        is SettingsDestination.BackupConnection -> "Connection"
        is SettingsDestination.AppInformation -> "App information"
    }

@Serializable
sealed interface ProviderRoute : SettingsRoute {
    @Serializable
    data object Selection : ProviderRoute

    @Serializable
    data class Editor(val provider: String) : ProviderRoute

    @Serializable
    data class ProviderMethods(val provider: String) : ProviderRoute

    @Serializable
    data class Authentication(val provider: String, val method: String, val draftId: String? = null) : ProviderRoute

    @Serializable
    data class Setup(val provider: String, val method: String) : ProviderRoute
}
