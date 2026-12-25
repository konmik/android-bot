package com.zoffl.android.bot.stateful.readiness

import com.zoffl.android.bot.gateway.permissions.AppPermissionState
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceControlState
import com.zoffl.android.bot.stateful.device.DeviceState
import com.zoffl.android.bot.stateful.permissions.AppPermissions
import com.zoffl.android.bot.stateful.search.SearchPreferences
import com.zoffl.android.bot.stateful.search.SearchSetupState
import com.zoffl.android.bot.stateful.search.SearchState
import com.zoffl.android.bot.stateful.search.StoredWebSearch
import com.zoffl.android.bot.stateful.settings.CredentialStatus
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ProviderSessionState
import com.zoffl.android.bot.stateful.settings.ProviderSetupState
import com.zoffl.android.bot.stateful.settings.ProviderState
import com.zoffl.android.bot.stateful.settings.ScreenCredentialState
import com.zoffl.android.bot.stateful.settings.ScreenCredentials
import com.zoffl.android.bot.stateful.settings.configuredDefaultModel
import com.zoffl.android.bot.stateful.settings.setupError
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.stateful
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine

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

fun isIncompleteReadiness(readiness: Readiness<*, *>): Boolean =
    readiness is Readiness.Partial || readiness == Readiness.NotSetUp

private fun providerSetupOf(partial: SetupPartial): ProviderSetupState? =
    (partial.provider as? Readiness.Partial)?.state

private fun isCheckingConfiguredModel(partial: SetupPartial): Boolean {
    val catalog = (providerSetupOf(partial) as? ProviderSetupState.NeedsDefault)?.catalog ?: return false
    return catalog.refreshing && catalog.configuredDefaultModel() != null
}

fun shouldShowModelSetup(partial: SetupPartial): Boolean =
    !isCheckingConfiguredModel(partial) && (providerSetupOf(partial) != null || partial.provider == Readiness.NotSetUp)

fun searchErrorOf(partial: SetupPartial): String? =
    ((partial.search as? Readiness.Partial)?.state as? SearchSetupState.Failed)?.error

private fun hasSetupError(partial: SetupPartial): Boolean =
    partial.provider.setupError() != null || searchErrorOf(partial) != null

private fun hasIncompleteDependency(partial: SetupPartial): Boolean =
    shouldShowModelSetup(partial) ||
        isIncompleteReadiness(partial.device) ||
        isIncompleteReadiness(partial.credential) ||
        isIncompleteReadiness(partial.search)

fun SetupStatus.hasIncompleteSetup(): Boolean = when (this) {
    is SetupReady -> false
    is SetupPartial -> permissions.missing.isNotEmpty() || hasSetupError(this) || hasIncompleteDependency(this)
}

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
    dispatchers: AppDispatchers,
) {
    private val stateful: Stateful<SetupStatus> = stateful(
        scope = CoroutineScope(Job() + dispatchers.mainImmediate),
        initial = setupReadiness(providers.state.value, device.state.value, credentials.state.value, search.state.value, permissions.state.value),
        reduce = { it },
        combined = combine(providers.state, device.state, credentials.state, search.state, permissions.state, ::setupReadiness),
    )
    val state: StateFlow<SetupStatus> = stateful.state
}
