package com.zoffl.mybot.ui.settings

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

@Serializable
enum class SettingsPage(val title: String, val parent: SettingsPage?) : NavKey {
    Home("Settings", null),
    Providers("Providers and models", Home),
    DefaultModel("Default model", Providers),
    DeviceControl("Device control", Home),
    ScreenCredential("Screen unlock", Home),
    BackupConnection("Connection", Home),
    AppInformation("App information", Home),
}
