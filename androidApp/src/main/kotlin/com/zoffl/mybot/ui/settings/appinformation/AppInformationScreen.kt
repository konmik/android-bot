package com.zoffl.mybot.ui.settings.appinformation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
    model.ramUpdates.collectAsStateWithLifecycle(initialValue = Unit, minActiveState = Lifecycle.State.RESUMED)
    val ramRows = when (val section = state.ram) {
        is UsageSectionState.Loading -> section.rows
        is UsageSectionState.Loaded -> section.rows
    }
    val diskRows = when (val section = state.disk) {
        is UsageSectionState.Loading -> section.rows
        is UsageSectionState.Loaded -> section.rows
    }
    SettingsPage(SettingsDestination.AppInformation()) {
        SettingsCategory(stringResource(R.string.app_info_category_app)) {
            SettingsRow(stringResource(R.string.app_info_version), state.version.asString())
        }
        SettingsCategory(
            stringResource(R.string.app_info_category_ram),
            loading = state.ram is UsageSectionState.Loading,
            loadingLabel = stringResource(R.string.app_info_ram_reading),
        ) {
            for (row in ramRows) SettingsRow(stringResource(row.labelRes), row.value?.asString().orEmpty())
        }
        SettingsCategory(
            stringResource(R.string.app_info_category_disk),
            loading = state.disk is UsageSectionState.Loading,
            loadingLabel = stringResource(R.string.app_info_disk_scanning),
        ) {
            for (row in diskRows) SettingsRow(stringResource(row.labelRes), row.value?.asString().orEmpty())
        }
    }
}
