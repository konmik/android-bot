package com.zoffl.android.bot.ui.settings.adbsetup

import android.content.Intent
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zoffl.android.bot.R
import com.zoffl.android.bot.ui.components.AppIconButton
import com.zoffl.android.bot.ui.components.AppOutlinedButton
import com.zoffl.android.bot.ui.components.TopBarLoadingSlot
import com.zoffl.android.bot.ui.settings.components.SettingsCategory
import com.zoffl.android.bot.ui.settings.components.SettingsGroup
import com.zoffl.android.bot.ui.settings.components.SettingsRow
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

private fun isTimeoutDisabled(connection: AdbSetupConnection): Boolean = when (connection) {
    AdbSetupConnection.Connected -> true
    AdbSetupConnection.DisableTimeoutRequired -> false
    is AdbSetupConnection.NotConnected -> connection.timeoutDisabled
}

@StringRes
private fun adbStatusTitleRes(connection: AdbSetupConnection): Int = when (connection) {
    AdbSetupConnection.Connected -> R.string.common_connected
    AdbSetupConnection.DisableTimeoutRequired -> R.string.adb_setup_status_timeout_enabled
    is AdbSetupConnection.NotConnected -> if (connection.waiting) R.string.adb_setup_status_waiting else R.string.common_disconnected
}

@StringRes
private fun adbStatusSummaryRes(connection: AdbSetupConnection): Int? = when (connection) {
    AdbSetupConnection.DisableTimeoutRequired -> R.string.adb_setup_status_timeout_summary
    else -> null
}

private fun adbStatusIcon(connection: AdbSetupConnection): ImageVector = when (connection) {
    AdbSetupConnection.Connected -> Icons.Outlined.Check
    AdbSetupConnection.DisableTimeoutRequired -> Icons.Outlined.Warning
    else -> Icons.Outlined.Settings
}

@Composable
private fun adbStatusContainerColor(connection: AdbSetupConnection): Color = when (connection) {
    AdbSetupConnection.Connected -> MaterialTheme.colorScheme.primaryContainer
    AdbSetupConnection.DisableTimeoutRequired -> MaterialTheme.colorScheme.errorContainer
    else -> MaterialTheme.colorScheme.surfaceContainerHigh
}

@Composable
private fun adbStatusIconColor(connection: AdbSetupConnection): Color = when (connection) {
    AdbSetupConnection.Connected -> MaterialTheme.colorScheme.onPrimaryContainer
    AdbSetupConnection.DisableTimeoutRequired -> MaterialTheme.colorScheme.onErrorContainer
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

private fun adbNoticeIcon(kind: AdbSetupNoticeKind): ImageVector = when (kind) {
    AdbSetupNoticeKind.Error -> Icons.Outlined.Warning
    AdbSetupNoticeKind.Success -> Icons.Outlined.Check
    AdbSetupNoticeKind.Info -> Icons.Outlined.Info
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AdbSetupScreen(
    onDone: () -> Unit,
    model: AdbSetupViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val notConnected = state.connection as? AdbSetupConnection.NotConnected
    var requesting by remember { mutableStateOf(false) }
    var blockedPermission by remember(notConnected?.missingPermission) { mutableStateOf<AdbPairingPermission?>(null) }
    val notificationSettings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        scope.launch { model.refreshPermissions() }
    }
    Scaffold(
        contentWindowInsets = ScaffoldDefaults.contentWindowInsets.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.device_control_android_debugging), fontSize = 22.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    AppIconButton(onClick = onDone) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    TopBarLoadingSlot(state.pairingFeedback is AdbPairingFeedback.InProgress, label = stringResource(R.string.adb_setup_pairing))
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background, scrolledContainerColor = MaterialTheme.colorScheme.background),
            )
        },
        bottomBar = {
            AdbSetupBottomBar(
                connection = state.connection,
                requesting = requesting,
                blockedPermission = blockedPermission,
                onOpenDeveloperOptions = { model.openDeveloperOptions() },
                onOpenNotificationSettings = {
                    notificationSettings.launch(
                        Intent(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(AndroidSettings.EXTRA_APP_PACKAGE, context.packageName),
                    )
                },
                onStartPairing = {
                    if (requesting) return@AdbSetupBottomBar
                    requesting = true
                    blockedPermission = null
                    scope.launch {
                        try {
                            blockedPermission = model.requestPairing()
                        } finally {
                            requesting = false
                        }
                    }
                },
            )
        },
    ) { insets ->
        Column(
            Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets).verticalScroll(rememberScrollState())
                .navigationBarsPadding().padding(horizontal = 16.dp).padding(top = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            SettingsGroup {
                AdbStatusRow(state.connection)
            }
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                PairingStepsCategory(isTimeoutDisabled(state.connection))
                val notice = state.pairingFeedback
                if (notice is AdbPairingFeedback.Notice) {
                    AdbStatusNoticeCard(stringResource(notice.messageRes), notice.kind)
                }
            }
            Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Icon(Icons.Outlined.Info, contentDescription = null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(stringResource(R.string.adb_setup_footer),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun AdbSetupBottomBar(
    connection: AdbSetupConnection,
    requesting: Boolean,
    blockedPermission: AdbPairingPermission?,
    onOpenDeveloperOptions: () -> Unit,
    onOpenNotificationSettings: () -> Unit,
    onStartPairing: () -> Unit,
) {
    when (connection) {
        AdbSetupConnection.Connected -> Unit
        AdbSetupConnection.DisableTimeoutRequired -> DisableTimeoutRequiredBottomBar(onOpenDeveloperOptions)
        is AdbSetupConnection.NotConnected -> PairingBottomBar(
            requesting = requesting,
            blockedPermission = blockedPermission,
            onOpenNotificationSettings = onOpenNotificationSettings,
            onStartPairing = onStartPairing,
        )
    }
}

@Composable
private fun DisableTimeoutRequiredBottomBar(onOpenDeveloperOptions: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.End,
    ) {
        Button(onClick = onOpenDeveloperOptions) { Text(stringResource(R.string.adb_setup_open_developer_options)) }
    }
}

@Composable
private fun PairingBottomBar(
    requesting: Boolean,
    blockedPermission: AdbPairingPermission?,
    onOpenNotificationSettings: () -> Unit,
    onStartPairing: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.End,
    ) {
        if (blockedPermission != null) {
            Text(
                stringResource(blockedPermission.messageRes),
                modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
            if (blockedPermission == AdbPairingPermission.Notifications) {
                AppOutlinedButton(onClick = onOpenNotificationSettings) { Text(stringResource(R.string.adb_setup_open_notification_settings)) }
            }
        }
        Button(onClick = onStartPairing, enabled = !requesting) {
            Text(stringResource(R.string.adb_setup_start_pairing))
        }
    }
}

@Composable
private fun AdbStatusRow(connection: AdbSetupConnection) {
    SettingsRow(
        title = stringResource(adbStatusTitleRes(connection)),
        summary = adbStatusSummaryRes(connection)?.let { stringResource(it) }.orEmpty(),
        icon = adbStatusIcon(connection),
        iconContainerColor = adbStatusContainerColor(connection),
        iconColor = adbStatusIconColor(connection),
    )
}

@Composable
private fun PairingStepsCategory(timeoutDisabled: Boolean) {
    SettingsCategory(stringResource(R.string.adb_setup_category_steps)) {
        PairingStep(
            1,
            stringResource(R.string.adb_setup_step_developer_title),
            stringResource(R.string.adb_setup_step_developer_summary),
        )
        PairingStep(
            2,
            stringResource(R.string.adb_setup_step_start_title),
            stringResource(R.string.adb_setup_step_start_summary),
        )
        PairingStep(
            3,
            stringResource(R.string.adb_setup_step_timeout_title),
            stringResource(R.string.adb_setup_step_timeout_summary),
            completed = timeoutDisabled,
        )
        PairingStep(
            4,
            stringResource(R.string.adb_setup_step_code_title),
            stringResource(R.string.adb_setup_step_code_summary),
        )
        PairingStep(
            5,
            stringResource(R.string.adb_setup_step_send_title),
            stringResource(R.string.adb_setup_step_send_summary),
        )
    }
}

@Composable
private fun AdbStatusNoticeCard(status: String, kind: AdbSetupNoticeKind) {
    val contentColor = if (kind == AdbSetupNoticeKind.Error) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(
                adbNoticeIcon(kind),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = contentColor,
            )
            Text(status, style = MaterialTheme.typography.bodyMedium, color = contentColor)
        }
    }
}

@Composable
private fun PairingStep(number: Int, title: String, summary: String, completed: Boolean = false) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(4.dp)) {
        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Box(
                Modifier.size(28.dp).background(
                    if (completed) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer,
                    CircleShape,
                ),
                contentAlignment = Alignment.Center,
            ) {
                if (completed) {
                    Icon(
                        Icons.Outlined.Check,
                        contentDescription = stringResource(R.string.adb_setup_step_completed),
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                } else {
                    Text(number.toString(), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSecondaryContainer)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
