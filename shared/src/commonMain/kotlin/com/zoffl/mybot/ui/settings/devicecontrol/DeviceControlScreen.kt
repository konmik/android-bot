package com.zoffl.mybot.ui.settings.devicecontrol

import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable

@Composable
internal fun DeviceControlScreen(connected: Boolean, enabled: Boolean, onOpen: () -> Unit) {
    Text(if (connected) "Android debugging connected." else "Android debugging disconnected.")
    Text("Allow screenshots, taps, text entry, and navigation through Android debugging. Stop active control from the MyBot notification.")
    Button(onClick = onOpen, enabled = enabled) { Text("Android debugging") }
}
