package com.zoffl.mybot

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import com.zoffl.mybot.ui.AppState
import com.zoffl.mybot.ui.AppStateService

@Composable
fun rememberAppState(inputs: AppState): AppStateService {
    val service = remember { AppStateService(inputs) }
    val previous = remember { mutableStateOf(inputs) }
    SideEffect {
        if (inputs != previous.value) service.update { current ->
            current.copy(chat = inputs.chat, projects = inputs.projects,
                providerCatalog = inputs.providerCatalog, providerFailure = inputs.providerFailure,
                providerAuth = inputs.providerAuth, deviceControlConnected = inputs.deviceControlConnected,
                credentialStatus = inputs.credentialStatus, appName = inputs.appName, appVersion = inputs.appVersion,
                modelReadiness = if (inputs.providerCatalog != previous.value.providerCatalog) inputs.modelReadiness else current.modelReadiness,
                settingsCatalog = if (current.settingsCatalog != null && inputs.providerCatalog != previous.value.providerCatalog)
                    inputs.providerCatalog else current.settingsCatalog)
        }
        previous.value = inputs
    }
    return service
}
