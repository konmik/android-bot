package com.zoffl.mybot.ui.settings.devicecontrol

import com.zoffl.mybot.ui.settings.SettingsDestination

import com.zoffl.mybot.ui.settings.components.SettingsPage

import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import com.zoffl.mybot.BuildConfig
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.zoffl.mybot.ui.AppStateService
import org.koin.compose.koinInject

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
fun DeviceControlScreen(onOpen: () -> Unit,
    service: AppStateService = koinInject(), model: DeviceControlViewModel = koinViewModel(parameters = { parametersOf(service) })) {
    val state by model.state.collectAsState()
    val connected = state.deviceControlConnected
    SettingsPage(SettingsDestination.DeviceControl()) {
        SettingsCategory("Control access") {
            SettingsRow("Android debugging", if (connected) "Connected" else "Disconnected", onClick = onOpen)
        }
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Outlined.Info, contentDescription = null, modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("Allow screenshots, taps, text entry, and navigation through Android debugging. Stop active control from the ${BuildConfig.APP_NAME} notification.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
