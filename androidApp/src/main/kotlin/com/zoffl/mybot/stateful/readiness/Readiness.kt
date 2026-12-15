package com.zoffl.mybot.stateful.readiness

import com.zoffl.mybot.gateway.permissions.AppPermissionState
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.permissions.AppPermissions
import com.zoffl.mybot.stateful.search.SearchPreferences
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.settings.CredentialStatus
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderSessionState
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

sealed interface Readiness<out R, out P> {
    data object Loading : Readiness<Nothing, Nothing>
    data object NotSetUp : Readiness<Nothing, Nothing>
    data class Ready<R>(val state: R) : Readiness<R, Nothing>
    data class Partial<P>(val state: P) : Readiness<Nothing, P>
}

sealed interface SetupStatus

data class SetupReady(
    val provider: ProviderSessionState,
    val device: DeviceControlState,
    val credential: ScreenCredentialState,
    val search: SearchPreferences,
) : SetupStatus

data class SetupPartial(
    val provider: ProviderState,
    val device: DeviceState,
    val credential: CredentialStatus,
    val search: SearchState,
    val permissions: AppPermissionState,
) : SetupStatus

private fun setupReadiness(
    providers: ProviderState,
    device: DeviceState,
    credentials: CredentialStatus,
    search: SearchState,
    permissions: AppPermissionState,
): SetupStatus = if (providers is Readiness.Ready && device is Readiness.Ready &&
    credentials is Readiness.Ready && search is Readiness.Ready && permissions.missing.isEmpty()
) {
    SetupReady(providers.state, device.state, credentials.state, search.state)
} else {
    SetupPartial(providers, device, credentials, search, permissions)
}

class SetupReadiness(
    providers: ProviderModelsClient,
    device: AndroidDeviceControl,
    credentials: ScreenCredentials,
    search: StoredWebSearch,
    permissions: AppPermissions,
    dispatcher: CoroutineDispatcher,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    val state: StateFlow<SetupStatus> = combine(providers.state, device.state, credentials.state, search.state, permissions.state, ::setupReadiness)
        .stateIn(scope, SharingStarted.Eagerly, setupReadiness(providers.state.value, device.state.value, credentials.state.value, search.state.value, permissions.state.value))
}
