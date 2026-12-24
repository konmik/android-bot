package com.zoffl.mybot.ui.settings.appinformation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.zoffl.mybot.R
import com.zoffl.mybot.ui.components.asString
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.ui.settings.components.SettingsPage
import com.zoffl.mybot.ui.settings.components.SettingsRow
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun AppInformationScreen(model: AppInformationViewModel = koinViewModel()) {
    val state by model.state.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(model, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            model.observeRam(waitFirst = state.ram is RamSectionState.Loaded)
        }
    }
    SettingsPage(SettingsDestination.AppInformation()) {
        SettingsCategory(stringResource(R.string.app_info_category_app)) {
            SettingsRow(stringResource(R.string.app_info_version), state.version?.asString().orEmpty())
        }
        RamUsageCategory(state.ram)
        DiskUsageCategory(state.disk)
    }
}

@Composable
private fun RamUsageCategory(section: RamSectionState) {
    val loaded = section as? RamSectionState.Loaded
    SettingsCategory(
        stringResource(R.string.app_info_category_ram),
        loading = section is RamSectionState.Loading,
        loadingLabel = stringResource(R.string.app_info_ram_reading),
    ) {
        SettingsRow(stringResource(R.string.app_info_row_app), loaded?.app?.asString().orEmpty())
        SettingsRow(stringResource(R.string.app_info_row_runtime), loaded?.runtime?.asString().orEmpty())
        SettingsRow(stringResource(R.string.app_info_row_other), loaded?.other?.asString().orEmpty())
    }
}

@Composable
private fun DiskUsageCategory(section: DiskSectionState) {
    val loaded = section as? DiskSectionState.Loaded
    SettingsCategory(
        stringResource(R.string.app_info_category_disk),
        loading = section is DiskSectionState.Loading,
        loadingLabel = stringResource(R.string.app_info_disk_scanning),
    ) {
        SettingsRow(stringResource(R.string.app_info_row_bots), loaded?.bots?.asString().orEmpty())
        SettingsRow(stringResource(R.string.app_info_row_runtime), loaded?.runtime?.asString().orEmpty())
        SettingsRow(stringResource(R.string.app_info_row_sandbox), loaded?.sandbox?.asString().orEmpty())
        SettingsRow(stringResource(R.string.app_info_row_other), loaded?.other?.asString().orEmpty())
    }
}
