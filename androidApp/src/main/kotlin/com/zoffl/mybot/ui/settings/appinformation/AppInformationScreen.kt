package com.zoffl.mybot.ui.settings.appinformation

import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.zoffl.mybot.ui.AppStateService
import org.koin.compose.koinInject

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.ui.settings.components.SettingsRow
import com.zoffl.mybot.monitor.SystemMonitor

@Composable
fun AppInformationScreen(
    monitor: SystemMonitor = koinInject(),
    service: AppStateService = koinInject(), model: AppInformationViewModel = koinViewModel(parameters = { parametersOf(service, monitor) })) {
    val appState by model.appState.collectAsState()
    val state by model.state.collectAsState()
    val appVersion = appState.appVersion
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(model, lifecycle) {
        model.setResumed(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val observer = LifecycleEventObserver { _, _ ->
            model.setResumed(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); model.setResumed(false) }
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
