package com.zoffl.mybot.ui.settings.appinformation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.ui.settings.components.SettingsPage
import com.zoffl.mybot.ui.settings.components.SettingsRow
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun AppInformationScreen(
    model: AppInformationViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(model, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            model.observeRam()
        }
    }
    SettingsPage(SettingsDestination.AppInformation()) {
        SettingsCategory("App") {
            SettingsRow("Version", state.version)
        }
        SettingsCategory("RAM", loading = state.ramLoading) {
            for (row in state.ramRows) SettingsRow(row.label, row.value)
        }
        SettingsCategory("Disk usage", loading = state.diskLoading) {
            for (row in state.diskRows) SettingsRow(row.label, row.value)
        }
    }
}
