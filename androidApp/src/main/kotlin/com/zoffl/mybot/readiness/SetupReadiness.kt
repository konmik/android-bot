package com.zoffl.mybot.readiness

import com.zoffl.mybot.device.DeviceControlState
import com.zoffl.mybot.device.DeviceState
import com.zoffl.mybot.search.SearchPreferences
import com.zoffl.mybot.search.SearchState
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.settings.ScreenCredentialState
import com.zoffl.mybot.settings.ProviderSessionState
import com.zoffl.mybot.settings.ProviderState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine

data class SetupReady(
    val provider: ProviderSessionState,
    val device: DeviceControlState,
    val credential: ScreenCredentialState,
    val search: SearchPreferences,
)

data class SetupPartial(
    val provider: ProviderState,
    val device: DeviceState,
    val credential: CredentialStatus,
    val search: SearchState,
)

typealias SetupStatus = Readiness<SetupReady, SetupPartial>

fun setupReadiness(
    providers: ProviderState,
    device: DeviceState,
    credentials: CredentialStatus,
    search: SearchState,
): SetupStatus = if (providers is Readiness.Ready && device is Readiness.Ready &&
    credentials is Readiness.Ready && search is Readiness.Ready) {
    Readiness.Ready(SetupReady(providers.state, device.state, credentials.state, search.state))
} else {
    Readiness.Partial(SetupPartial(providers, device, credentials, search))
}

fun setupReadiness(
    providers: StateFlow<ProviderState>,
    device: StateFlow<DeviceState>,
    credentials: StateFlow<CredentialStatus>,
    search: StateFlow<SearchState>,
): Flow<SetupStatus> = combine(providers, device, credentials, search, ::setupReadiness)
