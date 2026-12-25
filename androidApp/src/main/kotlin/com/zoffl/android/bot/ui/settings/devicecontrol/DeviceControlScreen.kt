package com.zoffl.android.bot.ui.settings.devicecontrol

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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.zoffl.android.bot.BuildConfig
import com.zoffl.android.bot.R
import com.zoffl.android.bot.ui.settings.SettingsDestination
import com.zoffl.android.bot.ui.settings.components.SettingsCategory
import com.zoffl.android.bot.ui.settings.components.SettingsPage
import com.zoffl.android.bot.ui.settings.components.SettingsRow
import com.zoffl.android.bot.ui.settings.components.SettingsSwitchRow
import com.zoffl.android.bot.util.Result
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun DeviceControlScreen(
    onOpen: () -> Unit,
    model: DeviceControlViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
    val scope = rememberCoroutineScope()
    val loadedAlwaysOn = (state.virtualScreen as? VirtualScreenSectionState.Loaded)?.alwaysOn
    var saving by remember { mutableStateOf(false) }
    var toggleError by remember(loadedAlwaysOn) { mutableStateOf<String?>(null) }

    SettingsPage(
        SettingsDestination.DeviceControl(),
        loading = state.virtualScreen is VirtualScreenSectionState.Loading,
    ) {
        SettingsCategory(stringResource(R.string.device_control_category_access)) {
            SettingsRow(
                stringResource(R.string.device_control_android_debugging),
                stringResource(if (state.connected) R.string.common_connected else R.string.common_disconnected),
                onClick = onOpen,
            )
        }
        VirtualScreenCategory(
            section = state.virtualScreen,
            saving = saving,
            error = toggleError,
            onToggleAlwaysOn = { enabled ->
                if (saving) return@VirtualScreenCategory
                saving = true
                toggleError = null
                scope.launch {
                    try {
                        val result = model.setVirtualScreenAlwaysOn(enabled)
                        if (result is Result.Failure) toggleError = result.error
                    } finally {
                        saving = false
                    }
                }
            },
        )
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(
                Icons.Outlined.Info,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                stringResource(R.string.device_control_footer, BuildConfig.APP_NAME),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun isVirtualScreenChecked(section: VirtualScreenSectionState): Boolean =
    section is VirtualScreenSectionState.Loaded && section.alwaysOn

private fun isVirtualScreenEnabled(section: VirtualScreenSectionState, saving: Boolean): Boolean =
    section is VirtualScreenSectionState.Loaded && !section.saving && !saving

@Composable
private fun VirtualScreenCategory(
    section: VirtualScreenSectionState,
    saving: Boolean,
    error: String?,
    onToggleAlwaysOn: (Boolean) -> Unit,
) {
    SettingsCategory(stringResource(R.string.device_control_category_virtual_screen)) {
        SettingsSwitchRow(
            title = stringResource(R.string.device_control_virtual_screen_always_on_title),
            summary = stringResource(R.string.device_control_virtual_screen_always_on_summary),
            checked = isVirtualScreenChecked(section),
            enabled = isVirtualScreenEnabled(section, saving),
            onCheckedChange = onToggleAlwaysOn,
        )
    }
    VirtualScreenErrorText(section, error)
}

@Composable
private fun VirtualScreenErrorText(section: VirtualScreenSectionState, error: String?) {
    if (section !is VirtualScreenSectionState.Loaded || error == null) return
    Text(
        error,
        modifier = Modifier.padding(horizontal = 16.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error,
    )
}
