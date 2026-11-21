package com.zoffl.mybot.ui.settings.adbsetup

import com.zoffl.mybot.ui.components.LoadingLayer

import org.koin.compose.viewmodel.koinViewModel
import com.zoffl.mybot.BuildConfig
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zoffl.mybot.stateful.device.AdbSetupStatusKind
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.ui.settings.components.SettingsGroup
import com.zoffl.mybot.ui.settings.components.SettingsRow

enum class AdbSetupConnection { Connected, Waiting, Disconnected }
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AdbSetupScreen(
    onDone: () -> Unit,
    model: AdbSetupViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
    val connection = state.connection
    val status = state.status
    val statusKind = state.kind
    val onStartPairing = model::requestPairing
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("Android debugging", fontSize = 22.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onDone) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background, scrolledContainerColor = MaterialTheme.colorScheme.background),
            )
        },
        bottomBar = {
            if (connection != AdbSetupConnection.Connected) {
                Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.End) {
                    Button(onClick = onStartPairing) { Text("Start pairing") }
                }
            }
        },
    ) { insets ->
        Box(Modifier.fillMaxSize().padding(insets)) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp).padding(top = 16.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                SettingsGroup {
                    SettingsRow(
                        title = when (connection) {
                            AdbSetupConnection.Connected -> "Connected"
                            AdbSetupConnection.Waiting -> "Waiting for Wireless debugging"
                            AdbSetupConnection.Disconnected -> "Disconnected"
                        },
                        icon = if (connection == AdbSetupConnection.Connected) Icons.Outlined.Check else Icons.Outlined.Settings,
                        iconContainerColor = if (connection == AdbSetupConnection.Connected) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surfaceContainerHigh,
                        iconColor = if (connection == AdbSetupConnection.Connected) MaterialTheme.colorScheme.onPrimaryContainer
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    SettingsCategory("Pair this phone") {
                        PairingStep(1, "Enable Wireless debugging", "Enable Developer options, then turn on Wireless debugging.")
                        PairingStep(2, "Show the pairing code", "Choose Pair device with pairing code. Keep the code dialog open.")
                        PairingStep(3, "Enter the code in ${BuildConfig.APP_NAME}", "Pull down notifications and enter the six digits in ${BuildConfig.APP_NAME}'s pairing notification.")
                    }
                    if (status.isNotEmpty() && statusKind != AdbSetupStatusKind.Progress) {
                        Surface(
                            modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                            shape = RoundedCornerShape(20.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                        ) {
                            Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Icon(when (statusKind) {
                                    AdbSetupStatusKind.Error -> Icons.Outlined.Warning
                                    AdbSetupStatusKind.Success -> Icons.Outlined.Check
                                    else -> Icons.Outlined.Info
                                },
                                    contentDescription = null, modifier = Modifier.size(20.dp),
                                    tint = if (statusKind == AdbSetupStatusKind.Error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(status, style = MaterialTheme.typography.bodyMedium,
                                    color = if (statusKind == AdbSetupStatusKind.Error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Icon(Icons.Outlined.Info, contentDescription = null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("The app finds the ports and connects automatically. Device control stays on this phone.",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            LoadingLayer(statusKind == AdbSetupStatusKind.Progress, Modifier.matchParentSize())
        }
    }
}

@Composable
private fun PairingStep(number: Int, title: String, summary: String) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(4.dp)) {
        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Box(Modifier.size(28.dp).background(MaterialTheme.colorScheme.secondaryContainer, CircleShape), contentAlignment = Alignment.Center) {
                Text(number.toString(), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSecondaryContainer)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
