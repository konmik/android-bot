package com.zoffl.mybot.readiness

import com.zoffl.mybot.device.DeviceControlState
import com.zoffl.mybot.search.SearchPreferences
import com.zoffl.mybot.settings.CredentialKind
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ProviderSessionState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine

data class SetupReadiness(
    val model: Readiness<ProviderCatalog>,
    val deviceControl: Readiness<DeviceControlState>,
    val credential: Readiness<CredentialKind>,
    val search: Readiness<SearchPreferences>,
) {
    val ready: Boolean
        get() = model is Readiness.Ready && deviceControl is Readiness.Ready &&
            credential is Readiness.Ready && search is Readiness.Ready
    val loading: Boolean
        get() = model == Readiness.Loading || deviceControl == Readiness.Loading ||
            credential == Readiness.Loading || search == Readiness.Loading
}

fun setupReadiness(
    providers: ProviderSessionState,
    device: DeviceControlState,
    credentials: CredentialStatus,
    search: SearchPreferences,
): SetupReadiness = SetupReadiness(providers.readiness, device.readiness, credentials.readiness, search.readiness)

fun setupReadiness(
    providers: StateFlow<ProviderSessionState>,
    device: StateFlow<DeviceControlState>,
    credentials: StateFlow<CredentialStatus>,
    search: StateFlow<SearchPreferences>,
): Flow<SetupReadiness> = combine(providers, device, credentials, search, ::setupReadiness)
