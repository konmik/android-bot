package com.zoffl.mybot.ui.main

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.permissions.AppPermission
import com.zoffl.mybot.gateway.permissions.AppPermissionState
import com.zoffl.mybot.gateway.permissions.PermissionRequest
import com.zoffl.mybot.stateful.permissions.AppPermissions
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.readiness.SetupPartial
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.readiness.SetupReady
import com.zoffl.mybot.stateful.readiness.SetupStatus
import com.zoffl.mybot.stateful.settings.configuredDefaultModel
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

sealed interface MainUiState {
    data class Setup(
        val permissions: AppPermissionState,
        val loading: Boolean,
        val showModelSetup: Boolean,
        val modelSetupError: String?,
        val searchSetupError: String?,
        val showDeviceControlSetup: Boolean,
        val showScreenCredentialSetup: Boolean,
        val showSearchSetup: Boolean,
    ) : MainUiState

    data class Ready(
        val permissions: AppPermissionState,
        val loading: Boolean,
        val projects: List<Project>,
    ) : MainUiState
}

val MainUiState.permissions: AppPermissionState
    get() = when (this) {
        is MainUiState.Setup -> permissions
        is MainUiState.Ready -> permissions
    }

val MainUiState.loading: Boolean
    get() = when (this) {
        is MainUiState.Setup -> loading
        is MainUiState.Ready -> loading
    }

sealed interface PermissionLaunchDecision {
    data class Runtime(val permission: AppPermission, val name: String) : PermissionLaunchDecision
    data class Settings(val permission: AppPermission, val action: String) : PermissionLaunchDecision
    data class AppDetails(val permission: AppPermission) : PermissionLaunchDecision
}

private fun mainState(projects: ProjectChatsState, setup: SetupStatus): MainUiState {
    if (setup is SetupReady) {
        return MainUiState.Ready(AppPermissionState(), loading = false, projects = projects.projects.projects)
    }
    val partial = setup as SetupPartial
    val permissions = partial.permissions
    val provider = partial.provider
    val providerSetup = (provider as? Readiness.Partial)?.state
    val catalog = providerSetup?.catalog
    val checkingModel = catalog?.refreshing == true && catalog.configuredDefaultModel() != null
    val loading = permissions.missing.isEmpty() && (
        checkingModel || listOf(provider, partial.device, partial.credential, partial.search).any { it == Readiness.Loading }
    )
    val showModelSetup = !checkingModel && (providerSetup != null || provider == Readiness.NotSetUp)
    val searchError = (partial.search as? Readiness.Partial)?.state?.error
    return MainUiState.Setup(
        permissions = permissions,
        loading = loading,
        showModelSetup = showModelSetup,
        modelSetupError = providerSetup?.error,
        searchSetupError = searchError,
        showDeviceControlSetup = partial.device is Readiness.Partial || partial.device == Readiness.NotSetUp,
        showScreenCredentialSetup = partial.credential is Readiness.Partial || partial.credential == Readiness.NotSetUp,
        showSearchSetup = partial.search is Readiness.Partial || partial.search == Readiness.NotSetUp,
    )
}

class MainViewModel(
    projects: ProjectChats,
    readiness: SetupReadiness,
    private val permissions: AppPermissions,
) : ViewModel() {
    private val stateful: Stateful<MainUiState> = stateful(
        scope = viewModelScope,
        initial = mainState(projects.state.value, readiness.state.value),
        reduce = { it },
        combined = combine(projects.state, readiness.state, ::mainState),
    )
    val state: StateFlow<MainUiState> = stateful.state

    suspend fun refreshPermissions() {
        permissions.refresh()
    }

    fun markPermissionRequested(permission: AppPermission) {
        viewModelScope.launch { permissions.requested(permission) }
    }

    fun decidePermissionLaunch(
        permission: AppPermission,
        permissionsState: AppPermissionState,
        shouldShowRationale: Boolean,
    ): PermissionLaunchDecision = when (val request = permission.request) {
        is PermissionRequest.Settings -> PermissionLaunchDecision.Settings(permission, request.action)
        is PermissionRequest.Runtime -> {
            val useSettings = permission in permissionsState.runtimeGranted ||
                (permission in permissionsState.requested && !shouldShowRationale)
            if (useSettings) PermissionLaunchDecision.AppDetails(permission)
            else PermissionLaunchDecision.Runtime(permission, request.name)
        }
    }
}
