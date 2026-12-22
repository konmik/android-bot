package com.zoffl.mybot.ui.settings.adbsetup

import android.content.Intent
import android.provider.Settings as AndroidSettings
import androidx.annotation.StringRes
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.zoffl.mybot.ui.components.AppIconButton
import com.zoffl.mybot.ui.components.AppOutlinedButton
import com.zoffl.mybot.ui.components.TopBarLoadingSlot

import org.koin.compose.viewmodel.koinViewModel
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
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
import com.zoffl.mybot.R
import com.zoffl.mybot.stateful.device.AdbSetupStatusKind
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.ui.settings.components.SettingsGroup
import com.zoffl.mybot.ui.settings.components.SettingsRow
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.launch

private data class AdbStatusDisplay(
    val activeBlocker: AdbPairingPermission?,
    @StringRes val statusRes: Int?,
    val kind: AdbSetupStatusKind,
)

private fun missingPermissionFor(state: AdbSetupUiState): AdbPairingPermission? = when (state) {
    is AdbSetupUiState.Waiting -> state.missingPermission
    is AdbSetupUiState.Disconnected -> state.missingPermission
    else -> null
}

private fun resolveStatusDisplay(
    state: AdbSetupUiState,
    permissionBlocker: AdbPairingPermission?,
): AdbStatusDisplay {
    val missing = missingPermissionFor(state)
    if (permissionBlocker != null && permissionBlocker == missing) {
        return AdbStatusDisplay(permissionBlocker, permissionBlocker.messageRes, AdbSetupStatusKind.Error)
    }
    return AdbStatusDisplay(null, state.statusRes, state.kind)
}

@StringRes
private fun adbStatusTitleRes(state: AdbSetupUiState): Int = when (state) {
    is AdbSetupUiState.Connected -> R.string.common_connected
    is AdbSetupUiState.TimeoutRequired -> R.string.adb_setup_status_timeout_enabled
    is AdbSetupUiState.Waiting -> R.string.adb_setup_status_waiting
    is AdbSetupUiState.Disconnected -> R.string.common_disconnected
}

@StringRes
private fun adbStatusSummaryRes(state: AdbSetupUiState): Int? = when (state) {
    is AdbSetupUiState.TimeoutRequired -> R.string.adb_setup_status_timeout_summary
    else -> null
}

private fun adbStatusIcon(state: AdbSetupUiState): ImageVector = when (state) {
    is AdbSetupUiState.Connected -> Icons.Outlined.Check
    is AdbSetupUiState.TimeoutRequired -> Icons.Outlined.Warning
    else -> Icons.Outlined.Settings
}

@Composable
private fun adbStatusContainerColor(state: AdbSetupUiState): Color = when (state) {
    is AdbSetupUiState.Connected -> MaterialTheme.colorScheme.primaryContainer
    is AdbSetupUiState.TimeoutRequired -> MaterialTheme.colorScheme.errorContainer
    else -> MaterialTheme.colorScheme.surfaceContainerHigh
}

@Composable
private fun adbStatusIconColor(state: AdbSetupUiState): Color = when (state) {
    is AdbSetupUiState.Connected -> MaterialTheme.colorScheme.onPrimaryContainer
    is AdbSetupUiState.TimeoutRequired -> MaterialTheme.colorScheme.onErrorContainer
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

private fun adbNoticeIcon(kind: AdbSetupStatusKind): ImageVector = when (kind) {
    AdbSetupStatusKind.Error -> Icons.Outlined.Warning
    AdbSetupStatusKind.Success -> Icons.Outlined.Check
    else -> Icons.Outlined.Info
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AdbSetupScreen(
    onDone: () -> Unit,
    model: AdbSetupViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
    var permissionBlocker by remember { mutableStateOf<AdbPairingPermission?>(null) }
    val display = resolveStatusDisplay(state, permissionBlocker)
    val packageName = LocalContext.current.packageName
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { }
    val scope = rememberCoroutineScope()
    val onStartPairing: () -> Unit = {
        scope.launch {
            permissionBlocker = when (val result = model.requestPairing()) {
                is Result.Success -> null
                is Result.Failure -> result.error
            }
        }
    }
    Scaffold(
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
                    TopBarLoadingSlot(display.kind == AdbSetupStatusKind.Progress, label = stringResource(R.string.adb_setup_pairing))
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background, scrolledContainerColor = MaterialTheme.colorScheme.background),
            )
        },
        bottomBar = {
            AdbSetupBottomBar(
                state = state,
                display = display,
                onOpenDeveloperOptions = {
                    settings.launch(
                        Intent(AndroidSettings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    )
                },
                onOpenNotificationSettings = {
                    settings.launch(
                        Intent(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(AndroidSettings.EXTRA_APP_PACKAGE, packageName)
                    )
                },
                onStartPairing = onStartPairing,
            )
        },
    ) { insets ->
        Column(
            Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp).padding(top = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            SettingsGroup {
                AdbStatusRow(state)
            }
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                PairingStepsCategory(state.timeoutDisabled)
                AdbStatusNotice(display)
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
    state: AdbSetupUiState,
    display: AdbStatusDisplay,
    onOpenDeveloperOptions: () -> Unit,
    onOpenNotificationSettings: () -> Unit,
    onStartPairing: () -> Unit,
) {
    when (state) {
        is AdbSetupUiState.Connected -> Unit
        is AdbSetupUiState.TimeoutRequired -> TimeoutRequiredBottomBar(onOpenDeveloperOptions)
        else -> PairingBottomBar(display, onOpenNotificationSettings, onStartPairing)
    }
}

@Composable
private fun TimeoutRequiredBottomBar(onOpenDeveloperOptions: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.End,
    ) {
        Button(onClick = onOpenDeveloperOptions) { Text(stringResource(R.string.adb_setup_open_developer_options)) }
    }
}

@Composable
private fun PairingBottomBar(
    display: AdbStatusDisplay,
    onOpenNotificationSettings: () -> Unit,
    onStartPairing: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.End,
    ) {
        if (display.activeBlocker != null && display.statusRes != null) {
            Text(
                stringResource(display.statusRes),
                modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (display.activeBlocker == AdbPairingPermission.Notifications) {
            AppOutlinedButton(onClick = onOpenNotificationSettings) { Text(stringResource(R.string.adb_setup_open_notification_settings)) }
        }
        Button(onClick = onStartPairing) { Text(stringResource(R.string.adb_setup_start_pairing)) }
    }
}

@Composable
private fun AdbStatusRow(state: AdbSetupUiState) {
    SettingsRow(
        title = stringResource(adbStatusTitleRes(state)),
        summary = adbStatusSummaryRes(state)?.let { stringResource(it) }.orEmpty(),
        icon = adbStatusIcon(state),
        iconContainerColor = adbStatusContainerColor(state),
        iconColor = adbStatusIconColor(state),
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
private fun AdbStatusNotice(display: AdbStatusDisplay) {
    val statusRes = display.statusRes
    if (display.activeBlocker == null && statusRes != null && display.kind != AdbSetupStatusKind.Progress) {
        AdbStatusNoticeCard(stringResource(statusRes), display.kind)
    }
}

@Composable
private fun AdbStatusNoticeCard(status: String, kind: AdbSetupStatusKind) {
    val contentColor = if (kind == AdbSetupStatusKind.Error) {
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
