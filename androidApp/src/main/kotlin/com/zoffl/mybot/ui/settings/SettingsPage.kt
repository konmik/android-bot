package com.zoffl.mybot.ui.settings

internal enum class SettingsPage(val title: String, val parent: SettingsPage?) {
    Home("Settings", null),
    Providers("Providers and models", Home),
    DefaultModel("Default model", Providers),
    DeviceControl("Device control", Home),
    ScreenCredential("Screen unlock", Home),
    BackupConnection("Connection", Home),
    AppInformation("App information", Home),
}
