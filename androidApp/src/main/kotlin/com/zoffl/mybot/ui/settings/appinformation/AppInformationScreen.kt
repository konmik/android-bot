package com.zoffl.mybot.ui.settings.appinformation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.zoffl.mybot.monitor.MonitorSnapshot
import com.zoffl.mybot.monitor.DiskSnapshot
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.ui.settings.components.SettingsRow

@Composable
internal fun AppInformationScreen(appVersion: String?, loadMonitor: suspend () -> MonitorSnapshot,
    loadDiskUsage: suspend () -> DiskSnapshot, active: Boolean) {
    val model: AppInformationViewModel = androidx.lifecycle.viewmodel.compose.viewModel()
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
        for (row in model.ramRows) SettingsRow(row.label, row.value)
    }
    SettingsCategory("Disk usage") {
        for (row in model.diskRows) SettingsRow(row.label, row.value)
    }
}
