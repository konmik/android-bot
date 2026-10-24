package com.zoffl.mybot.ui.settings

internal enum class SettingsPage(val title: String, val parent: SettingsPage?) {
    Home("Settings", null),
    Providers("Providers and models", Home),
    DeviceControl("Device control", Home),
    BackupConnection("Connection", Home),
}
