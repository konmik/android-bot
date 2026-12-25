package com.zoffl.android.bot.ui

import com.zoffl.android.bot.ui.settings.ProviderRoute
import com.zoffl.android.bot.ui.settings.SettingsDestination
import com.zoffl.android.bot.ui.settings.SettingsRoute
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class NavigationSerializationTest {
    @Test
    fun restoredAppDestinationsKeepTheirProjectAndNestedEditorArguments() {
        assertEquals(Destination.AdbSetup("device-pairing"), Json.decodeFromString(
            Destination.serializer(),
            """{"type":"com.zoffl.android.bot.ui.Destination.AdbSetup","id":"device-pairing"}""",
        ))
        val destinations: List<Destination> = listOf(
            Destination.Main("workspace-main"),
            Destination.NewProject("project-create"),
            Destination.ProjectDetails("project-alpha"),
            Destination.Chat("project-alpha"),
            Destination.Chat(),
            Destination.AdbSetup("device-pairing"),
            Destination.Settings(SettingsDestination.SearchEditor("engine-alpha", true)),
            Destination.Settings(SettingsDestination.SearchEditor("engine-beta", false)),
        )
        for (destination in destinations) {
            val saved = Json.encodeToString(Destination.serializer(), destination)
            assertEquals(destination, Json.decodeFromString(Destination.serializer(), saved))
        }
    }

    @Test
    fun settingsRoutesKeepTheirScreenTypeAndLaunchArguments() {
        assertEquals(SettingsDestination.DeviceControl("device-settings"), Json.decodeFromString(
            SettingsRoute.serializer(),
            """{"type":"com.zoffl.android.bot.ui.settings.SettingsDestination.DeviceControl","id":"device-settings"}""",
        ))
        val routes: List<SettingsRoute> = listOf(
            SettingsDestination.Home("settings-home"),
            SettingsDestination.Providers("configured-providers"),
            SettingsDestination.DefaultModel("preferred-model"),
            SettingsDestination.Search("search-settings"),
            SettingsDestination.SearchCatalogue("engine-catalogue"),
            SettingsDestination.SearchEditor("engine-alpha", true),
            SettingsDestination.SearchEditor("engine-beta", false),
            SettingsDestination.DeviceControl("device-settings"),
            SettingsDestination.ScreenCredential("screen-security"),
            SettingsDestination.BackupConnection("backup-endpoint"),
            SettingsDestination.AppInformation("application-details"),
            SettingsDestination.DataPolicy("data-policy"),
            SettingsDestination.Licenses("open-source-licenses"),
            ProviderRoute.Authentication("provider-alpha", "oauth"),
        )
        for (route in routes) {
            val saved = Json.encodeToString(SettingsRoute.serializer(), route)
            assertEquals(route, Json.decodeFromString(SettingsRoute.serializer(), saved))
        }
    }

    @Test
    fun providerRoutesKeepTheSelectedProviderAndAuthenticationMethod() {
        val routes: List<ProviderRoute> = listOf(
            ProviderRoute.Selection,
            ProviderRoute.Editor("provider-beta"),
            ProviderRoute.Editor("provider-delta"),
            ProviderRoute.ProviderMethods("provider-alpha"),
            ProviderRoute.Authentication("provider-beta", "oauth"),
            ProviderRoute.Authentication("provider-beta", "oauth", draftId = "account-draft"),
            ProviderRoute.Authentication("provider-beta", "api_key", draftId = "key-draft"),
            ProviderRoute.Setup("provider-delta", "api_key"),
        )
        for (route in routes) {
            val saved = Json.encodeToString(ProviderRoute.serializer(), route)
            assertEquals(route, Json.decodeFromString(ProviderRoute.serializer(), saved))
        }
    }
}
