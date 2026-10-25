package com.zoffl.mybot.ui.settings

internal enum class SettingsPage(val title: String, val parent: SettingsPage?) {
    Home("Settings", null),
    DefaultModel("Default model", Home),
    DeviceControl("Device control", Home),
    BackupConnection("Connection", Home),
}
