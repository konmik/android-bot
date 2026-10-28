package com.zoffl.mybot

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zoffl.mybot.ui.AppState
import com.zoffl.mybot.ui.AppStateService

internal class AppStateFixtureViewModel(initial: AppState) : ViewModel() {
    val service = AppStateService(initial)
    var previous = initial
}

@Composable
fun rememberAppState(inputs: AppState): AppStateService {
    val fixture = viewModel<AppStateFixtureViewModel> { AppStateFixtureViewModel(inputs) }
    val service = fixture.service
    SideEffect {
        if (inputs != fixture.previous) service.update { current ->
            current.copy(chat = inputs.chat, projects = inputs.projects,
                providerCatalog = inputs.providerCatalog, providerFailure = inputs.providerFailure,
                providerAuth = inputs.providerAuth, deviceControlConnected = inputs.deviceControlConnected,
                credentialStatus = inputs.credentialStatus, appName = inputs.appName, appVersion = inputs.appVersion,
                modelReadiness = if (inputs.providerCatalog != fixture.previous.providerCatalog) inputs.modelReadiness else current.modelReadiness,
                settingsCatalog = if (current.settingsCatalog != null && inputs.providerCatalog != fixture.previous.providerCatalog)
                    inputs.providerCatalog else current.settingsCatalog)
        }
        fixture.previous = inputs
    }
    return service
}
