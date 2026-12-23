package com.zoffl.mybot.ui.settings.devicecontrol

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
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.R
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.ui.settings.components.SettingsPage
import com.zoffl.mybot.ui.settings.components.SettingsRow
import com.zoffl.mybot.ui.settings.components.SettingsSwitchRow
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun DeviceControlScreen(
    onOpen: () -> Unit,
    model: DeviceControlViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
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
            onToggleAlwaysOn = model::setVirtualScreenAlwaysOn,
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

@Composable
private fun VirtualScreenCategory(
    section: VirtualScreenSectionState,
    onToggleAlwaysOn: (Boolean) -> Unit,
) {
    val checked = section is VirtualScreenSectionState.Loaded && section.alwaysOn
    val enabled = section is VirtualScreenSectionState.Loaded && !section.saving
    SettingsCategory(stringResource(R.string.device_control_category_virtual_screen)) {
        SettingsSwitchRow(
            title = stringResource(R.string.device_control_virtual_screen_always_on_title),
            summary = stringResource(R.string.device_control_virtual_screen_always_on_summary),
            checked = checked,
            enabled = enabled,
            onCheckedChange = onToggleAlwaysOn,
        )
    }
    if (section is VirtualScreenSectionState.Loaded) {
        section.error?.let { error ->
            Text(
                error,
                modifier = Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}
