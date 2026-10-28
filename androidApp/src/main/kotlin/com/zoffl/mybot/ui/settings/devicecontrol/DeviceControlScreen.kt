package com.zoffl.mybot.ui.settings.devicecontrol

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.zoffl.mybot.ui.AppStateService
import org.koin.compose.koinInject
import androidx.lifecycle.viewmodel.compose.viewModel

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.ui.settings.components.SettingsRow

@Composable
internal fun DeviceControlScreen(onOpen: () -> Unit,
    service: AppStateService = koinInject(), model: DeviceControlViewModel = viewModel { DeviceControlViewModel(service) }) {
    val state by model.state.collectAsState()
    val connected = state.deviceControlConnected
    val enabled = state.settings.enabled
    SettingsCategory("Control access") {
        SettingsRow("Android debugging", if (connected) "Connected" else "Disconnected", enabled = enabled, onClick = onOpen)
    }
    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(Icons.Outlined.Info, contentDescription = null, modifier = Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("Allow screenshots, taps, text entry, and navigation through Android debugging. Stop active control from the MyBot notification.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
