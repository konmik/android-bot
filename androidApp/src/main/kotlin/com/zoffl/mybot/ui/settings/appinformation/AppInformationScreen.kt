package com.zoffl.mybot.ui.settings.appinformation

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.zoffl.mybot.ui.AppStateService
import org.koin.compose.koinInject
import androidx.lifecycle.viewmodel.compose.viewModel

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.zoffl.mybot.monitor.MonitorSnapshot
import com.zoffl.mybot.monitor.DiskSnapshot
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.ui.settings.components.SettingsRow

@Composable
internal fun AppInformationScreen(loadMonitor: suspend () -> MonitorSnapshot,
    loadDiskUsage: suspend () -> DiskSnapshot,
    service: AppStateService = koinInject(), model: AppInformationViewModel = viewModel { AppInformationViewModel(service) }) {
    val appState by model.appState.collectAsState()
    val state by model.state.collectAsState()
    val active = appState.settings.page == com.zoffl.mybot.ui.settings.SettingsDestination.AppInformation
    val appVersion = appState.appVersion
    val load by rememberUpdatedState(loadMonitor)
    val loadDisk by rememberUpdatedState(loadDiskUsage)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    androidx.compose.runtime.DisposableEffect(model) { onDispose { model.clear() } }
    LaunchedEffect(lifecycle, active) {
        if (!active) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { model.observeRam { load() } }
    }
    LaunchedEffect(lifecycle, active) {
        if (!active) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { model.loadDisk { loadDisk() } }
    }
    SettingsCategory("App") {
        SettingsRow("Version", model.versionLabel(appVersion))
    }
    SettingsCategory("RAM") {
        for (row in model.ramRows(state.snapshot)) SettingsRow(row.label, row.value)
    }
    SettingsCategory("Disk usage") {
        for (row in model.diskRows(state.disk)) SettingsRow(row.label, row.value)
    }
}
