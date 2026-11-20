package com.zoffl.mybot.ui.settings.appinformation

import com.zoffl.mybot.ui.settings.SettingsDestination

import com.zoffl.mybot.ui.settings.components.SettingsPage

import org.koin.compose.viewmodel.koinViewModel
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.ui.settings.components.SettingsRow

@Composable
fun AppInformationScreen(
    model: AppInformationViewModel = koinViewModel()) {
    val state by model.state.collectAsState()
    val appVersion = state.appVersion
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(model, lifecycle) {
        model.setResumed(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val observer = LifecycleEventObserver { _, _ ->
            model.setResumed(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); model.setResumed(false) }
    }
    SettingsPage(SettingsDestination.AppInformation()) {
        SettingsCategory("App") {
            SettingsRow("Version", model.versionLabel(appVersion))
        }
        SettingsCategory("RAM", loading = state.snapshot == null) {
            for (row in model.ramRows(state.snapshot)) SettingsRow(row.label, row.value)
        }
        SettingsCategory("Disk usage", loading = state.disk == null) {
            for (row in model.diskRows(state.disk)) SettingsRow(row.label, row.value)
        }
    }
}
