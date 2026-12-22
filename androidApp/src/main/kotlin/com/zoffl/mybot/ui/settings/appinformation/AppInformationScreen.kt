package com.zoffl.mybot.ui.settings.appinformation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
        SettingsCategory("App") { SettingsRow("Version", state.version) }
        SettingsCategory("RAM", loading = state.ram is UsageSectionState.Loading, loadingLabel = "Reading") {
            for (row in ramRows) SettingsRow(row.label, row.value)
        }
        SettingsCategory("Disk usage", loading = state.disk is UsageSectionState.Loading, loadingLabel = "Scanning") {
            for (row in diskRows) SettingsRow(row.label, row.value)
        }
    }
}
